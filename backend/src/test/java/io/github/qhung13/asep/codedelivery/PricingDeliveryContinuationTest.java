package io.github.qhung13.asep.codedelivery;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryPreparation.*;

/** Explicit synthetic oracle; these fixtures never mint live authority. */
class PricingDeliveryContinuationTest {
    @TempDir Path root;
    final Instant now=Instant.parse("2026-11-25T00:00:00Z");
    final AtomicReference<Instant> time=new AtomicReference<>(now);
    final Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return time.get();}};
    Path base,historical,output;long uid;VnT16PricingController.Evidence old;
    ProtectedCandidateController.Job job;
    final AtomicInteger tests=new AtomicInteger();
    void fixture()throws Exception{
        var setup=new VnT16PricingControllerTest();setup.root=root;base=setup.base();uid=((Number)Files.getAttribute(root,"unix:uid")).longValue();
        historical=Files.createDirectory(root.resolve("old"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        output=Files.createDirectory(root.resolve("new"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var oracle=new VnT16PricingController(base,historical,uid,Clock.fixed(now.minusSeconds(3600),ZoneOffset.UTC),p->{
            var results=new ArrayList<Map<String,Object>>();for(int i=0;i<8;i++)results.add(Map.of("name","synthetic-"+i,"passed",true));
            return new VnT16PricingController.Result(0,JdbcDeliveryLedger.JSON.writeValueAsBytes(Map.of("profile","vn-t16-pricing-oracle-v1","discovered",8,"executed",8,"skipped",0,"failed",0,"results",results)));
        },uid);
        old=oracle.sealAndVerify(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),3,"a".repeat(64),"price * (1 - discountPercent / 100)");
        job=new ProtectedCandidateController.Job(UUID.randomUUID(),old.candidate().runId(),old.candidate().attemptId(),6,UUID.randomUUID(),"vn-t16-local-v1",1,VnT16PricingController.BASE,"b".repeat(64));
    }
    PricingDeliveryContinuation continuation(boolean pass){
        return new PricingDeliveryContinuation(historical,base,output,uid,(source,request)->{
            tests.incrementAndGet();return new ProtectedCandidateController.VerificationReport(8,pass?8:0,pass?0:8,0,pass?0:1,false,"c".repeat(64),VnT16PricingController.ORACLE,VnT16PricingController.IMAGE);
        },clock,uid);
    }
    Profile profile(){return new Profile(PricingDeliveryProfile.PROFILE,VnT16PricingController.ORACLE,VnT16PricingController.IMAGE,8,Duration.ofSeconds(300));}
    @Test void validatedEvidenceGrantsReadAndTraversalOnlyToTheProtectedGroup() throws Exception {
        fixture();
        var request = continuation(true).prepare(job, old.evidenceId()).request();
        Path operations = output.resolve("operations"), batch = operations.resolve(request.operationId().toString());
        for (Path directory : List.of(operations, batch, batch.resolve("objects"), batch.resolve("objects/blob"))) {
            assertEquals(PosixFilePermissions.fromString("rwxr-x---"), Files.getPosixFilePermissions(directory));
            assertEquals(Files.getAttribute(output, "unix:gid"), Files.getAttribute(directory, "unix:gid"));
        }
        for (String file : List.of("request.json", "seal.json", "verification.json", "index.json")) {
            Path evidence = batch.resolve(file);
            assertEquals(PosixFilePermissions.fromString("rw-r-----"), Files.getPosixFilePermissions(evidence));
            assertEquals(Files.getAttribute(output, "unix:gid"), Files.getAttribute(evidence, "unix:gid"));
        }
    }
    @Test void newPolicyPurposeKeepsEpochOneHistoryAndRequiresNewBoundRequest()throws Exception{
        fixture();byte[] before=Files.readAllBytes(historical.resolve(job.runId().toString()).resolve("evidence.json"));
        var nextJob=new ProtectedCandidateController.Job(job.operationId(),job.runId(),job.producerAttemptId(),7,job.grantId(),job.policyId(),2,job.baseSha(),job.safeCiProfileSha256());
        var next=continuation(true);var store=next.prepare(nextJob,old.evidenceId());
        assertEquals(7,store.request().runVersion());assertEquals(2,store.request().policyEpoch());assertEquals(1,old.candidate().policyEpoch());
        assertArrayEquals(before,Files.readAllBytes(historical.resolve(job.runId().toString()).resolve("evidence.json")));
        next.prepare(nextJob,old.evidenceId());assertEquals(1,tests.get());
        assertThrows(IllegalStateException.class,()->next.prepare(job,old.evidenceId()));assertEquals(1,tests.get());
    }
    @Test void expiredHistoryPreservedAndSameCandidateFreshProofNeverRefreshesOnReplay()throws Exception{
        fixture();Path oldFile=historical.resolve(old.candidate().runId().toString()).resolve("evidence.json");byte[] before=Files.readAllBytes(oldFile);
        var next=continuation(true);var published=next.prepare(job,old.evidenceId());var r=published.request();
        assertEquals(old.candidate().commitSha(),r.candidateCommitSha());assertEquals(old.candidate().treeSha(),r.candidateTreeSha());
        assertNotEquals(old.candidate().manifestSha256(),r.manifestSha256());assertEquals(6,r.runVersion());assertEquals(1,tests.get());
        assertEquals(old.seal().writerStoppedAt(),published.seal(r.sealReceiptId()).writerStoppedAt());assertEquals(now,published.seal(r.sealReceiptId()).sealedAt());
        assertArrayEquals(before,Files.readAllBytes(oldFile));assertEquals(r,next.prepare(job,old.evidenceId()).request());assertEquals(1,tests.get());
        assertTrue(new TestProjectDeliveryPreparation(published,published,profile(),clock).prepare(r).draft().title().startsWith("Draft: ASEP VN-T16 pricing "));
        byte[] pack=GitReceivePack.createRequest(r,published);int at=-1;
        for(int i=0;i<pack.length-4;i++)if(new String(pack,i,4,java.nio.charset.StandardCharsets.US_ASCII).equals("PACK")){at=i;break;}
        assertTrue(at>0);assertEquals(4,java.nio.ByteBuffer.wrap(pack,at+8,4).getInt());
        time.set(now.plusSeconds(301));assertThrows(IllegalStateException.class,()->next.prepare(job,old.evidenceId()));
        assertEquals(1,tests.get());assertArrayEquals(before,Files.readAllBytes(oldFile));
    }
    @Test void failedFreshTestsLeaveReservationAndNoBlindRetry()throws Exception{
        fixture();var next=continuation(false);assertThrows(IllegalStateException.class,()->next.prepare(job,old.evidenceId()));
        assertFalse(Files.exists(output.resolve("operations").resolve(job.operationId().toString())));
        Path retained = output.resolve("operations/.issuing-" + job.operationId());
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(retained));
        assertThrows(IllegalStateException.class,()->next.prepare(job,old.evidenceId()));assertEquals(1,tests.get());
    }
    @Test void wrongProducerAndTamperedObjectFailBeforeOracle()throws Exception{
        fixture();var next=continuation(true);
        var bad=new ProtectedCandidateController.Job(job.operationId(),job.runId(),UUID.randomUUID(),6,job.grantId(),job.policyId(),1,job.baseSha(),job.safeCiProfileSha256());
        assertThrows(IllegalStateException.class,()->next.prepare(bad,old.evidenceId()));assertEquals(0,tests.get());
        Files.write(historical.resolve(job.runId().toString()).resolve("objects/candidate.tree"),new byte[]{1,2,3});
        assertThrows(IllegalStateException.class,()->next.prepare(job,old.evidenceId()));assertEquals(0,tests.get());
    }
    @Test void wrongTrustedProfileDeniedAndOwnerRendererStatesPricingScope()throws Exception{
        fixture();var published=continuation(true).prepare(job,old.evidenceId());var r=published.request();
        var probe=new Profile("d".repeat(64),"e".repeat(64),"f".repeat(64),2,Duration.ofSeconds(300));
        assertThrows(IllegalStateException.class,()->new TestProjectDeliveryPreparation(published,published,probe,clock).prepare(r));
        String review=OwnerApprovalCommand.review(r,300,false);
        assertTrue(review.contains("src/pricing.js"));assertTrue(review.contains(r.bodyHash()));assertFalse(review.contains("Exact probe content"));
    }
    @Test void fourObjectPackIsAcceptedByRealReceivePackAndMainIsUnchanged()throws Exception{
        fixture();var store=continuation(true).prepare(job,old.evidenceId());var r=store.request();
        try(var remote=new NativeGitLabFixture(root.resolve("native"))){
            // A complete shallow baseline contains the unchanged scaffold blob;
            // ancestors are a fixture boundary, not data fetched during CI.
            for(var entry:Map.of("base.commit",ObjectType.COMMIT,"base.tree",ObjectType.TREE,"src.tree",ObjectType.TREE,"pricing.js",ObjectType.BLOB).entrySet())remote.put(entry.getValue(),Files.readAllBytes(base.resolve(entry.getKey())));
            byte[] readme=getClass().getResourceAsStream("/acceptance/vn-t16/baseline-readme.txt").readAllBytes();
            assertEquals("90587ceefd95858ba21c24d91d673cb10f4a80c5",remote.put(ObjectType.BLOB,readme));
            Files.writeString(remote.bare.resolve("shallow"),VnT16PricingController.BASE+"\n");remote.move("main",VnT16PricingController.BASE);
            byte[] result=NativeGitLabFixture.git(GitReceivePack.createRequest(r,store),"--git-dir="+remote.bare,"receive-pack","--stateless-rpc",remote.bare.toString());
            GitReceivePack.confirmed(result,r.sourceBranch());assertEquals(r.candidateCommitSha(),remote.head(r.sourceBranch()));assertEquals(r.expectedTargetSha(),remote.head("main"));
        }
    }
}
