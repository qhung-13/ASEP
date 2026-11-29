package io.github.qhung13.asep.codedelivery;

import io.github.qhung13.asep.integration.internal.jira.PricingSuccessorJiraFixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static io.github.qhung13.asep.codedelivery.DeliveryRecord.State.*;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryPreparation.ObjectType;
import static org.junit.jupiter.api.Assertions.*;

class PricingSuccessorPostgresTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings={"lost-response", "expired", "revoked", "wrong-hash", "stale-revision", "interrupted", "unknown", "ambiguous"})
    void independentlyFencedSuccessorPreservesOriginalOperation(String scenario) throws Exception {
        var database=DeliveryDatabaseFixture.runtime();
        var fixture=new PricingDeliveryContinuationTest();
        fixture.root=Files.createDirectory(root.resolve("candidate"));
        fixture.fixture();
        fixture.job=new ProtectedCandidateController.Job(fixture.job.operationId(),fixture.job.runId(),
                fixture.job.producerAttemptId(),8,fixture.job.grantId(),fixture.job.policyId(),3,
                fixture.job.baseSha(),fixture.job.safeCiProfileSha256());
        var historical=fixture.continuation(true).prepare(fixture.job,fixture.old.evidenceId());
        var original=historical.request();
        fixture.output=Files.createDirectory(fixture.root.resolve("successor"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        fixture.time.set(Instant.now());
        var job=new ProtectedCandidateController.Job(original.operationId(),original.runId(),original.attemptId(),
                original.runVersion(),UUID.randomUUID(),original.policyId(),original.policyEpoch()+1,
                original.baseSha(),original.safeCiProfileSha256());
        var fresh=fixture.continuation(true).prepareSuccessor(job,fixture.old.evidenceId(),original);
        var request=fresh.request();
        byte[] prior=Files.readAllBytes(historicalDir(fixture,original).resolve("seal.json"));
        var records=new ProtectedEnrollmentFixture(root.resolve("enrollment"),request);
        var successor=new PricingDeliverySuccessor(original.bodyHash(),2,request,
                records.digest(request.operationId()+".json"),"c".repeat(64),Instant.now().plusSeconds(120));
        var ledger=new JdbcTestProjectDeliveryLedger(database);
        var stored=ledger.admit(original);
        ledger.observe(stored,new TestProjectRemoteReconciliation.Observation(true,true,null,false,List.of(),original.expectedTargetSha()));
        var initial=ledger.find(original.operationId());
        assertEquals(MANUAL_RECONCILIATION_REQUIRED,initial.mergeRequest());
        assertEquals(2,initial.revision());
        UUID message=UUID.randomUUID();
        new DeliveryIntentInbox(database).accept(new DeliveryIntentInbox.Envelope(message,original.operationId(),
                original.bodyHash(),DeliveryIntentInbox.Envelope.hash(message,original.operationId(),original.bodyHash()),
                UUID.randomUUID(),original));
        var owner=new JdbcPricingSuccessor(DeliveryDatabaseFixture.issuer(),"asep_delivery_issuer",records.clock);
        var runtime=new JdbcPricingSuccessor(database,"asep_delivery_issuer",records.clock);
        assertThrows(RuntimeException.class,()->owner.approve(successor,"APPROVE "+request.bodyHash()));
        assertThrows(RuntimeException.class,()->runtime.approve(successor,"APPROVE "+successor.bodyHash()));
        if(scenario.equals("stale-revision")) {
            ledger.observe(initial,new TestProjectRemoteReconciliation.Observation(true,true,null,true,List.of(),original.expectedTargetSha()));
            assertThrows(RuntimeException.class,()->owner.approve(successor,"APPROVE "+successor.bodyHash()));
            return;
        }
        if(scenario.equals("unknown")) {
            ledger.observe(initial,new TestProjectRemoteReconciliation.Observation(true,true,null,true,List.of(),original.expectedTargetSha()));
            assertTrue(ledger.claimPush(ledger.find(original.operationId())).applied());
            assertThrows(RuntimeException.class,()->owner.approve(successor,"APPROVE "+successor.bodyHash()));
            return;
        }
        owner.approve(successor,"APPROVE "+successor.bodyHash());
        assertThrows(RuntimeException.class,()->owner.approve(successor,"APPROVE "+successor.bodyHash()));

        try(var remote=new NativeGitLabFixture(root.resolve("native"))) {
            configureBase(remote,fixture.base);
            remote.pageOneLinks=true;
            var channel=new DeliveryMessagePump.Channel(){
                public DeliveryIntentInbox.Envelope claim(){throw new AssertionError("intent must not be redispatched");}
                public void acknowledge(UUID id,String hash,UUID token){throw new AssertionError("intent must not be reacknowledged");}
                public void outcome(TestProjectDeliveryRecord.Callback callback){}
            };
            var currentPolicy=new TestProjectCurrentPolicyVerifier((run,attempt)->new TestProjectCurrentPolicyVerifier.Snapshot(
                    run,attempt,request.runVersion(),"DELIVERY_PENDING",request.policyId(),request.policyEpoch(),request.projectId(),
                    "main",request.baseSha(),request.expectedTargetSha(),true,records.clock.instant(),
                    request.operationId(),request.bodyHash(),successor.expiresAt()),records.clock,Duration.ofSeconds(10));
            var gets=new java.util.concurrent.atomic.AtomicInteger();
            Path freshness=Files.createDirectory(root.resolve("freshness"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path faults=Files.createDirectory(root.resolve("faults"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            var controls=new PricingDeliveryControls(original,
                    PricingSuccessorJiraFixture.reader(freshness,original.operationId(),successor.bodyHash(),records.clock,gets),
                    faults,true,fixture.uid);
            var context=new ProtectedDeliveryExecutor.Context(fresh,fixture.profile(),records.enrollment,records,
                    database,currentPolicy,channel,remote.origin(),records.clock,controls);
            assertThrows(RuntimeException.class,()->ProtectedDeliveryExecutor.openSuccessor(context,false,original,successor,"asep_delivery_issuer"));
            var proposed=scenario.equals("wrong-hash")?new PricingDeliverySuccessor(original.bodyHash(),2,request,
                    successor.enrollmentSha256(),"d".repeat(64),successor.expiresAt()):successor;
            if(scenario.equals("revoked")) {
                try(var db=DeliveryDatabaseFixture.issuer().getConnection();
                        var statement=db.prepareStatement("INSERT INTO code_delivery.pricing_successor_revocations(operation_id) VALUES (?)")) {
                    statement.setObject(1,original.operationId());
                    assertEquals(1,statement.executeUpdate());
                }
            }
            if(scenario.equals("expired"))records.clock.advance(121);
            if(scenario.equals("interrupted"))runtime.start(successor);
            if(scenario.equals("ambiguous"))remote.incompleteMrs=true;
            if(scenario.equals("lost-response")) {
                try(var executor=ProtectedDeliveryExecutor.openSuccessor(context,true,original,proposed,"asep_delivery_issuer")) {
                    var result=executor.run();
                    assertTrue(result.pushClaimed());
                    assertTrue(result.mrClaimed(),()->"push="+result.push()+" mr="+result.mergeRequest()
                            +" race="+result.residualRace()+" nativePushes="+remote.pushes.get()
                            +" source="+remote.head(original.sourceBranch())+" Jira calls="+gets.get());
                    assertEquals(MANUAL_RECONCILIATION_REQUIRED,result.mergeRequest());
                    assertTrue(result.knownMrIids().isEmpty());
                    assertThrows(RuntimeException.class,executor::run);
                }
                var recovery=new ProtectedDeliveryExecutor.Context(historical,fixture.profile(),records.enrollment,records,
                        database,currentPolicy,channel,remote.origin(),records.clock);
                int writeLoads=records.writeLoads.get();
                try(var executor=ProtectedDeliveryExecutor.open(recovery,false,false)) {
                    var result=executor.run();
                    assertEquals(original,result.request());
                    assertEquals(CONFIRMED,result.push());
                    assertEquals(CONFIRMED,result.mergeRequest());
                    assertEquals(Set.of(1L),result.knownMrIids());
                    assertTrue(result.exactRemoteCandidateObserved());
                    assertTrue(executor.run().exactRemoteCandidateObserved());
                }
                assertEquals(writeLoads,records.writeLoads.get());
                assertEquals(original.candidateCommitSha(),remote.head(original.sourceBranch()));
                assertEquals(original.expectedTargetSha(),remote.head("main"));
                assertEquals(2,gets.get());
                for(String step:List.of("PUSH","DRAFT")){
                    assertTrue(Files.isRegularFile(freshness.resolve(original.operationId()+"/"+step+".reserved")));
                    assertTrue(Files.isRegularFile(freshness.resolve(original.operationId()+"/"+step+".confirmed")));
                }
                assertEquals(1,remote.pushes.get());
                assertEquals(1,remote.creates.get());
            } else {
                if(scenario.equals("ambiguous")) {
                    try(var executor=ProtectedDeliveryExecutor.openSuccessor(context,true,original,proposed,"asep_delivery_issuer")) {
                        assertEquals(initial,executor.run());
                    }
                } else {
                    assertThrows(RuntimeException.class,()->{
                        try(var executor=ProtectedDeliveryExecutor.openSuccessor(context,true,original,proposed,"asep_delivery_issuer")) {
                            executor.run();
                        }
                    });
                }
                assertEquals(initial,ledger.find(original.operationId()));
                assertEquals(0,gets.get());
                assertEquals(0,remote.pushes.get());
                assertEquals(0,remote.creates.get());
            }
            assertEquals(original,ledger.find(original.operationId()).request());
            assertArrayEquals(prior,Files.readAllBytes(historicalDir(fixture,original).resolve("seal.json")));
            assertEquals(0,remote.forbidden.get());
        }
    }

    private static Path historicalDir(PricingDeliveryContinuationTest fixture,TestProjectDeliveryRequest original) {
        return fixture.root.resolve("new/operations").resolve(original.operationId().toString());
    }

    private void configureBase(NativeGitLabFixture remote,Path base)throws Exception{
        for(var entry:Map.of("base.commit",ObjectType.COMMIT,"base.tree",ObjectType.TREE,
                "src.tree",ObjectType.TREE,"pricing.js",ObjectType.BLOB).entrySet()) {
            remote.put(entry.getValue(),Files.readAllBytes(base.resolve(entry.getKey())));
        }
        try(var readme=getClass().getResourceAsStream("/acceptance/vn-t16/baseline-readme.txt")){
            assertEquals("90587ceefd95858ba21c24d91d673cb10f4a80c5",remote.put(ObjectType.BLOB,readme.readAllBytes()));
        }
        Files.writeString(remote.bare.resolve("shallow"),VnT16PricingController.BASE+"\n");
        remote.advertiseShallowBaselineAsComplete=true;
        remote.move("main",VnT16PricingController.BASE);
    }
}
