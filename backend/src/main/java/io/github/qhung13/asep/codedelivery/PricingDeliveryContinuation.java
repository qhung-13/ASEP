package io.github.qhung13.asep.codedelivery;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryPreparation.*;

/** Revalidation of an already completed pricing candidate, never another writer,
 * model call, old receipt refresh or workflow transition. Explicit Owner-reviewed
 * installation and Go continuation permit remain separate mandatory capabilities. */
public final class PricingDeliveryContinuation {
    private final Path historical,base,root;private final long uid,baseUid;
    private final ProtectedCandidateController.IndependentVerifier verifier;private final Clock clock;
    public PricingDeliveryContinuation(Path historical,Path base,Path root,long uid,
            ProtectedCandidateController.IndependentVerifier verifier,Clock clock){this(historical,base,root,uid,verifier,clock,0);}
    PricingDeliveryContinuation(Path historical,Path base,Path root,long uid,
            ProtectedCandidateController.IndependentVerifier verifier,Clock clock,long baseUid){
        this.historical=historical;this.base=base;this.root=root;this.uid=uid;this.baseUid=baseUid;this.verifier=verifier;this.clock=clock;
    }
    public ControllerEvidenceStore prepare(ProtectedCandidateController.Job job,UUID historicalEvidenceId){
        return prepare(job,historicalEvidenceId,null);
    }
    ControllerEvidenceStore prepareSuccessor(ProtectedCandidateController.Job job,UUID historicalEvidenceId,
            TestProjectDeliveryRequest predecessor){
        if(!job.operationId().equals(predecessor.operationId()) || !job.runId().equals(predecessor.runId())
                || !job.producerAttemptId().equals(predecessor.attemptId()) || job.deliveryRunVersion()!=predecessor.runVersion()
                || job.policyEpoch()-1!=predecessor.policyEpoch() || job.grantId().equals(predecessor.ownerGrantId())
                || !job.safeCiProfileSha256().equals(predecessor.safeCiProfileSha256()))throw denied();
        return prepare(job,historicalEvidenceId,predecessor);
    }
    private ControllerEvidenceStore prepare(ProtectedCandidateController.Job job,UUID historicalEvidenceId,
            TestProjectDeliveryRequest predecessor){
        String phase="historical-binding";
        try{
            var profile=new Profile(PricingDeliveryProfile.PROFILE,VnT16PricingController.ORACLE,VnT16PricingController.IMAGE,8,java.time.Duration.ofSeconds(300));
            boolean freshScope = VnT16PricingController.MVP_POLICY.equals(job.policyId());
            boolean versionAllowed = freshScope
                    ? predecessor == null && job.policyEpoch() == 1 && job.deliveryRunVersion() == 6
                    : "vn-t16-local-v1".equals(job.policyId())
                        && (predecessor != null || PricingContinuationCommand.version(job.deliveryRunVersion(),job.policyEpoch()));
            if (!versionAllowed || !job.baseSha().equals(VnT16PricingController.BASE)) throw denied();
            Path old=historical.resolve(job.runId().toString());
            var prior=JdbcDeliveryLedger.JSON.readValue(ProtectedOperatorFiles.read(old,old.resolve("evidence.json"),uid,16384,false),VnT16PricingController.Evidence.class);
            var c=prior.candidate();var original=prior.seal();var tested=prior.verification();
            if(!prior.evidenceId().equals(historicalEvidenceId)||!c.runId().equals(job.runId())||!c.attemptId().equals(job.producerAttemptId())
                ||c.runVersion()!=3||!c.policyId().equals(job.policyId())||c.policyEpoch()!=1||!c.baseSha().equals(job.baseSha())
                ||!original.runId().equals(c.runId())||!original.attemptId().equals(c.attemptId())
                ||!tested.runId().equals(c.runId())||!tested.attemptId().equals(c.attemptId())
                ||!original.commitSha().equals(c.commitSha())||!original.treeSha().equals(c.treeSha())||!original.manifestSha256().equals(c.manifestSha256())
                ||!tested.manifestSha256().equals(c.manifestSha256())||!tested.sealReceiptId().equals(original.receiptId())
                ||original.writerStoppedAt()==null||original.writerStoppedAt().isAfter(original.sealedAt())
                ||!original.expiresAt().isAfter(original.sealedAt())||tested.issuedAt().isBefore(original.sealedAt())
                ||!tested.profileSha256().equals(profile.profileSha256())||!tested.harnessSha256().equals(profile.harnessSha256())||!tested.imageSha256().equals(profile.imageSha256())
                ||tested.discovered()!=8||tested.executed()!=8||tested.skipped()!=0||tested.failed()!=0||tested.exitCode()!=0||tested.timedOut())throw denied();
            phase="publication-scope";
            ProtectedOperatorFiles.directory(root,uid,false);Path operations=root.resolve("operations");
            int group = (int) Files.getAttribute(root, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            if(!Files.exists(operations,LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(operations,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                publishAccess(operations, group, 02750);
            }
            ProtectedOperatorFiles.directory(operations,uid,false);Path published=operations.resolve(job.operationId().toString());
            if (group != (int) Files.getAttribute(operations, "unix:gid", LinkOption.NOFOLLOW_LINKS)
                    || ((int) Files.getAttribute(operations,"unix:mode",LinkOption.NOFOLLOW_LINKS) & 0050) != 0050) throw denied();
            if(Files.exists(published,LinkOption.NOFOLLOW_LINKS)){
                var existing=new ControllerEvidenceStore(root,uid,job.operationId());var r=existing.request();
                if(!r.runId().equals(c.runId())||!r.attemptId().equals(c.attemptId())||!r.candidateCommitSha().equals(c.commitSha())
                    ||!r.candidateTreeSha().equals(c.treeSha())||r.runVersion()!=job.deliveryRunVersion()||r.policyEpoch()!=job.policyEpoch()||!r.ownerGrantId().equals(job.grantId())||!r.safeCiProfileSha256().equals(job.safeCiProfileSha256()))throw denied();
                new TestProjectDeliveryPreparation(existing,existing,profile,clock).prepare(r);return existing; // no refreshing expired replay
            }
            phase="historical-objects";
            var objects=new LinkedHashMap<String,byte[]>();
            for(var item:Map.of("base.commit",ObjectType.COMMIT,"candidate.commit",ObjectType.COMMIT,"base.tree",ObjectType.TREE,
                    "src.tree",ObjectType.TREE,"candidate.tree",ObjectType.TREE,"candidate-src.tree",ObjectType.TREE,"pricing.js",ObjectType.BLOB).entrySet()){
                phase="historical-object-"+item.getKey();
                byte[] bytes=ProtectedOperatorFiles.read(old,old.resolve("objects").resolve(item.getKey()),uid,1048576,false);
                objects.put(item.getValue().name().toLowerCase()+"/"+TestProjectDeliveryPreparation.gitId(item.getValue(),bytes),bytes);
            }
            phase="historical-baseline";
            byte[] baseline=ProtectedOperatorFiles.read(base,base.resolve("pricing.js"),baseUid,4096,false);
            if(!TestProjectDeliveryPreparation.gitId(ObjectType.BLOB,baseline).equals(VnT16PricingController.BASE_BLOB))throw denied();
            objects.put("blob/"+VnT16PricingController.BASE_BLOB,baseline);
            phase="historical-source";
            byte[] source=ProtectedOperatorFiles.read(old,old.resolve("objects/pricing.js"),uid,4096,false);
            UUID sealId=UUID.randomUUID(),testId=UUID.randomUUID();
            var partial=request(job,c,"0".repeat(64),sealId,testId);
            var r=request(job,c,PricingDeliveryProfile.manifest(partial,TestProjectDeliveryPreparation.gitId(ObjectType.BLOB,source),source),sealId,testId);
            phase="pricing-shape";
            if(predecessor!=null&&(!r.candidateCommitSha().equals(predecessor.candidateCommitSha())
                ||!r.candidateTreeSha().equals(predecessor.candidateTreeSha())
                ||!r.manifestSha256().equals(predecessor.manifestSha256())))throw denied();
            PricingDeliveryProfile.inspect(r,(type,sha,bound)->objects.get(type.name().toLowerCase()+"/"+sha));
            // Stable exclusive reservation survives failure/lost response; a
            // second invocation must not issue another fresh receipt batch.
            phase="exclusive-reservation";
            Path stage=Files.createDirectory(operations.resolve(".issuing-"+job.operationId()),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            for(var entry:objects.entrySet()){
                Path target=stage.resolve("objects").resolve(entry.getKey());Files.createDirectories(target.getParent(),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---")));
                ProtectedCandidateController.write(target,entry.getValue());
            }
            ProtectedCandidateController.write(stage.resolve("request.json"),JdbcDeliveryLedger.JSON.writeValueAsBytes(r));
            // Existing writer-stop time is retained. Fresh sealing describes the
            // independently rehashed immutable snapshot, not a new implementation.
            var now=clock.instant();var seal=new Seal(sealId,c.runId(),c.attemptId(),c.baseSha(),c.commitSha(),c.treeSha(),r.manifestSha256(),original.writerStoppedAt(),now,now.plusSeconds(300));
            Path frozen=stage.resolve("objects/blob/"+TestProjectDeliveryPreparation.gitId(ObjectType.BLOB,source));
            Files.setPosixFilePermissions(frozen,PosixFilePermissions.fromString("r--r--r--"));
            phase="independent-tests";
            var report=verifier.verify(frozen,r);
            if(report.discovered()!=8||report.executed()!=8||report.skipped()!=0||report.failed()!=0||report.exitCode()!=0||report.timedOut()
                ||!report.harnessSha256().equals(VnT16PricingController.ORACLE)||!report.imageSha256().equals(VnT16PricingController.IMAGE))throw denied();
            var at=clock.instant();var proof=new Verification(testId,c.runId(),c.attemptId(),sealId,r.manifestSha256(),profile.profileSha256(),report.harnessSha256(),report.imageSha256(),report.logsSha256(),8,8,0,0,0,false,at,at.plusSeconds(300));
            byte[] rb=JdbcDeliveryLedger.JSON.writeValueAsBytes(r),sb=JdbcDeliveryLedger.JSON.writeValueAsBytes(seal),vb=JdbcDeliveryLedger.JSON.writeValueAsBytes(proof);
            ProtectedCandidateController.write(stage.resolve("seal.json"),sb);ProtectedCandidateController.write(stage.resolve("verification.json"),vb);
            ProtectedCandidateController.write(stage.resolve("index.json"),JdbcDeliveryLedger.JSON.writeValueAsBytes(new ControllerEvidenceStore.Index(ControllerEvidenceStore.digest(rb),ControllerEvidenceStore.digest(sb),ControllerEvidenceStore.digest(vb))));
            var receipts=new Receipts(){public Seal seal(UUID id){return seal.receiptId().equals(id)?seal:null;}public Verification verification(UUID id){return proof.receiptId().equals(id)?proof:null;}};
            phase="final-preparation";
            new TestProjectDeliveryPreparation((type,sha,bound)->ProtectedOperatorFiles.read(stage,stage.resolve("objects/"+type.name().toLowerCase()+"/"+sha),uid,bound,false),receipts,profile,clock).prepare(r);
            // Promote only the new, validated batch. Keep the staging root private until its contents are ready.
            try (var entries = Files.walk(stage)) {
                for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                    boolean directory = Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS);
                    if (!directory && !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) throw denied();
                    publishAccess(entry, group, directory ? 02750 : entry.equals(frozen) ? 0440 : 0640);
                }
            }
            Files.move(stage,published,StandardCopyOption.ATOMIC_MOVE);
            try(var channel=java.nio.channels.FileChannel.open(operations,java.nio.file.StandardOpenOption.READ)){channel.force(true);}
            var result=new ControllerEvidenceStore(root,uid,job.operationId());new TestProjectDeliveryPreparation(result,result,profile,clock).prepare(r);return result;
        }catch(Exception failure){throw new IllegalStateException("Pricing continuation stopped at "+phase+" ("+failure.getClass().getSimpleName()+")");}
    }
    private static void publishAccess(Path path, int group, int mode) throws java.io.IOException {
        if (group != (int) Files.getAttribute(path, "unix:gid", LinkOption.NOFOLLOW_LINKS)) throw denied();
        Files.setAttribute(path, "unix:mode", mode, LinkOption.NOFOLLOW_LINKS);
        try (var channel = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }
    private static TestProjectDeliveryRequest request(ProtectedCandidateController.Job j,VnT16PricingController.Candidate c,String manifest,UUID seal,UUID test){
        return new TestProjectDeliveryRequest(j.operationId(),c.runId(),c.attemptId(),j.deliveryRunVersion(),j.grantId(),j.policyId(),j.policyEpoch(),c.baseSha(),c.baseSha(),c.commitSha(),c.treeSha(),manifest,seal,test,PricingDeliveryProfile.PROFILE,j.safeCiProfileSha256());
    }
    private static IllegalStateException denied(){return new IllegalStateException("Pricing continuation unavailable; preserve original artifacts and reconcile");}
}
