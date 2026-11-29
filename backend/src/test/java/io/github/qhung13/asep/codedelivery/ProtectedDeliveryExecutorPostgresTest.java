package io.github.qhung13.asep.codedelivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class ProtectedDeliveryExecutorPostgresTest {
    @TempDir Path root;
    static final class Scenario implements AutoCloseable {
        final NativeGitLabFixture remote;
        final ControllerEvidenceStore store;
        final ProtectedEnrollmentFixture records;
        final ProtectedDeliveryExecutor.Context context;
        final OwnerGrantAuthority issuer;
        Scenario(Path root)throws Exception{
            var database=DeliveryDatabaseFixture.runtime();remote=new NativeGitLabFixture(root.resolve("git"));
            var controller=new ProtectedCandidateControllerTest();controller.root=Files.createDirectory(root.resolve("candidate"));
            store=controller.controller(controller.actualProcess()).produce(new ProtectedCandidateController.Job(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),3,UUID.randomUUID(),"runtime-fixture",1,remote.baseSha,"d".repeat(64)));
            var request=store.request();records=new ProtectedEnrollmentFixture(root.resolve("enrollment"),request);
            issuer=new OwnerGrantAuthority(DeliveryDatabaseFixture.issuer(),"asep_delivery_issuer");issuer.approve(request,300);
            var owner=new TestProjectOwnerGrantVerifier(new JdbcOwnerGrantSource(database),records.clock);
            var policy=new TestProjectCurrentPolicyVerifier((run,attempt)->new TestProjectCurrentPolicyVerifier.Snapshot(run,attempt,request.runVersion(),"DELIVERY_PENDING",request.policyId(),request.policyEpoch(),request.projectId(),"main",request.baseSha(),request.expectedTargetSha(),true,records.clock.instant(),request.operationId(),request.bodyHash(),records.clock.instant().plusSeconds(60)),records.clock,Duration.ofSeconds(10));
            UUID message=UUID.randomUUID();var envelope=new DeliveryIntentInbox.Envelope(message,request.operationId(),request.bodyHash(),DeliveryIntentInbox.Envelope.hash(message,request.operationId(),request.bodyHash()),UUID.randomUUID(),request);
            var channel=new DeliveryMessagePump.Channel(){public DeliveryIntentInbox.Envelope claim(){return envelope;}public void acknowledge(UUID id,String hash,UUID token){}public void outcome(TestProjectDeliveryRecord.Callback callback){}};
            context=new ProtectedDeliveryExecutor.Context(store,controller.profile,records.enrollment,records,database,new TestProjectTrustedEvidenceComposite(owner,policy),channel,remote.origin(),records.clock);
        }
        @Override public void close()throws Exception{remote.close();}
    }
    @Test void actualAssemblyCompletesAndReconcilesAfterGrantPermitAndWriterRemoval()throws Exception{
        try(var s=new Scenario(root)){
            try(var executor=ProtectedDeliveryExecutor.open(s.context,true,true)){assertTrue(executor.run().exactRemoteCandidateObserved());assertTrue(executor.publishOutcomes()>0);}
            assertEquals(1,s.remote.pushes.get());assertEquals(1,s.remote.creates.get());
            s.issuer.revoke(s.store.request());Files.delete(s.records.root.resolve(s.store.request().operationId()+".json"));Files.delete(s.records.root.resolve("write.credential"));
            int writes=s.records.writeLoads.get();s.records.clock.advance(360);
            try(var executor=ProtectedDeliveryExecutor.open(s.context,false,false)){assertTrue(executor.run().exactRemoteCandidateObserved());executor.publishOutcomes();}
            assertEquals(writes,s.records.writeLoads.get());assertEquals(1,s.remote.pushes.get());assertEquals(1,s.remote.creates.get());
        }
    }
    @Test void scheduledLostMrResponsePersistsUncertaintyThenReadOnlyConfirmsWithoutResend()throws Exception{
        try(var s=new Scenario(root)){
            Path faults=Files.createDirectory(root.resolve("faults"),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            long uid=((Number)Files.getAttribute(faults,"unix:uid")).longValue();var checks=new java.util.ArrayList<io.github.qhung13.asep.integration.VnT16DeliveryFreshness.Step>();
            var c=s.context;var controls=new PricingDeliveryControls(s.store.request(),checks::add,faults,true,uid);
            var bounded=new ProtectedDeliveryExecutor.Context(c.store(),c.profile(),c.enrollment(),c.credentials(),c.database(),c.authority(),c.channel(),c.origin(),c.clock(),controls);
            s.remote.beforeMr=()->{var claimed=new JdbcTestProjectDeliveryLedger(c.database()).find(s.store.request().operationId());assertEquals(DeliveryRecord.State.IN_PROGRESS,claimed.mergeRequest());assertTrue(claimed.mrClaimed());assertEquals(DeliveryRecord.State.CONFIRMED,claimed.push());};
            try(var executor=ProtectedDeliveryExecutor.open(bounded,true,true)){
                var observed=executor.run();assertEquals(DeliveryRecord.State.MANUAL_RECONCILIATION_REQUIRED,observed.push());assertEquals(DeliveryRecord.State.MANUAL_RECONCILIATION_REQUIRED,observed.mergeRequest());
                assertEquals(s.store.request().candidateCommitSha(),observed.lastConfirmedPushHead());
                assertTrue(observed.mrClaimed());assertTrue(observed.knownMrIids().isEmpty());assertFalse(observed.exactRemoteCandidateObserved());executor.publishOutcomes();
            }
            assertEquals(1,s.remote.pushes.get());assertEquals(1,s.remote.creates.get());
            s.issuer.revoke(s.store.request());Files.delete(s.records.root.resolve(s.store.request().operationId()+".json"));Files.delete(s.records.root.resolve("write.credential"));
            int writeLoads=s.records.writeLoads.get();
            for(int n=0;n<2;n++)try(var recovery=ProtectedDeliveryExecutor.open(bounded,false,false)){
                var actual=recovery.run();assertEquals(DeliveryRecord.State.CONFIRMED,actual.push());assertEquals(DeliveryRecord.State.CONFIRMED,actual.mergeRequest());assertTrue(actual.exactRemoteCandidateObserved());assertEquals(java.util.Set.of(1L),actual.knownMrIids());recovery.publishOutcomes();
            }
            assertEquals(writeLoads,s.records.writeLoads.get());assertEquals(2,checks.size());assertEquals(1,s.remote.pushes.get());assertEquals(1,s.remote.creates.get());assertEquals(0,s.remote.forbidden.get());
        }
    }
    @ParameterizedTest @ValueSource(strings={"current","revoked","expired"})
    void unclaimedInventoryFailureContinuesOnlyWithCurrentAuthority(String authority)throws Exception{
        try(var s=new Scenario(root)){
            var request=s.store.request();
            var ledger=new JdbcTestProjectDeliveryLedger(s.context.database());
            s.remote.pageOneLinks=true;
            s.remote.incompleteMrs=true;
            try(var blocked=ProtectedDeliveryExecutor.open(s.context,true,true)){
                var original=blocked.run();
                assertEquals(2,original.revision());
                assertEquals(DeliveryRecord.State.PLANNED,original.push());
                assertEquals(DeliveryRecord.State.MANUAL_RECONCILIATION_REQUIRED,original.mergeRequest());
                assertFalse(original.pushClaimed());assertFalse(original.mrClaimed());
                blocked.publishOutcomes();
            }
            assertEquals(0,s.remote.pushes.get());assertEquals(0,s.remote.creates.get());
            s.remote.incompleteMrs=false;
            if(authority.equals("revoked"))s.issuer.revoke(request);
            if(authority.equals("expired"))s.records.clock.advance(301);
            try(var reconcile=ProtectedDeliveryExecutor.open(s.context,false,false)){
                var observed=reconcile.run();
                assertEquals(3,observed.revision());assertEquals(request,observed.request());
                assertEquals(DeliveryRecord.State.PLANNED,observed.mergeRequest());
                assertFalse(observed.pushClaimed());assertFalse(observed.mrClaimed());
                reconcile.publishOutcomes();
            }
            assertEquals(0,s.remote.pushes.get());assertEquals(0,s.remote.creates.get());
            if(!authority.equals("current")){
                assertThrows(RuntimeException.class,()->ProtectedDeliveryExecutor.open(s.context,true,true));
                assertEquals(3,ledger.find(request.operationId()).revision());
                assertEquals(0,s.remote.pushes.get());assertEquals(0,s.remote.creates.get());
                return;
            }
            try(var executor=ProtectedDeliveryExecutor.open(s.context,true,true)){
                assertTrue(executor.run().exactRemoteCandidateObserved());
                assertTrue(executor.run().exactRemoteCandidateObserved());
            }
            assertEquals(1,s.remote.pushes.get());assertEquals(1,s.remote.creates.get());
            assertEquals(request,ledger.find(request.operationId()).request());
        }
    }
    @ParameterizedTest @ValueSource(strings={"disabled","tampered-report","missing-report","read-fingerprint","write-fingerprint","wrong-project","expired"})
    void invalidCapabilitiesCannotSendOrReserveLedger(String fault)throws Exception{
        try(var s=new Scenario(root)){
            var p=s.records.enrollment.require(s.store.request());var fact=p.facts().values().iterator().next();Path report=s.records.root.resolve("evidence/"+fact.evidenceSha256()+".json");
            switch(fault){case "tampered-report"->Files.writeString(report,"{}");case "missing-report"->Files.delete(report);
                case "read-fingerprint"->s.records.write("read.credential","changed".getBytes());case "write-fingerprint"->s.records.write("write.credential","changed".getBytes());
                case "wrong-project"->s.remote.wrongProject=true;case "expired"->s.records.clock.advance(301);default->{}}
            assertThrows(RuntimeException.class,()->{try(var executor=ProtectedDeliveryExecutor.open(s.context,true,!fault.equals("disabled"))){executor.run();}});
            assertEquals(0,s.remote.pushes.get());assertEquals(0,s.remote.creates.get());
            assertThrows(DeliveryException.class,()->new JdbcTestProjectDeliveryLedger(s.context.database()).find(s.store.request().operationId()));
            if(fault.equals("disabled")){assertEquals(0,s.records.readLoads.get());assertEquals(0,s.records.writeLoads.get());}
        }
    }
    @ParameterizedTest @ValueSource(strings={"expiry","write-rotation","read-rotation","lost-push","lost-mr"})
    void revalidationAndUnknownRecoveryNeverRepeatWrites(String fault)throws Exception{
        try(var s=new Scenario(root)){
            s.remote.losePush=fault.equals("lost-push");s.remote.loseMr=fault.equals("lost-mr");
            s.remote.beforePush=()->{try{switch(fault){case "expiry"->s.records.clock.advance(301);case "write-rotation"->s.records.write("write.credential","rotated".getBytes());case "read-rotation"->s.records.write("read.credential","rotated".getBytes());default->{}}}catch(Exception failure){throw new IllegalStateException(failure);}};
            try(var executor=ProtectedDeliveryExecutor.open(s.context,true,true)){assertFalse(executor.run().exactRemoteCandidateObserved()&&!fault.equals("lost-mr"));}
            assertEquals(1,s.remote.pushes.get());assertEquals(fault.equals("lost-mr")?1:0,s.remote.creates.get());
            Files.delete(s.records.root.resolve(s.store.request().operationId()+".json"));int writes=s.records.writeLoads.get();
            for(int i=0;i<2;i++)try(var recovery=ProtectedDeliveryExecutor.open(s.context,false,false)){recovery.run();recovery.publishOutcomes();}
            assertEquals(writes,s.records.writeLoads.get());assertEquals(1,s.remote.pushes.get());assertEquals(fault.equals("lost-mr")?1:0,s.remote.creates.get());
        }
    }
}
