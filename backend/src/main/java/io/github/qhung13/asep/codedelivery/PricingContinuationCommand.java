package io.github.qhung13.asep.codedelivery;

import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Fixed installation only. Adds no agent endpoint, default service, model call,
 * old-evidence rewrite or implicit approval. Root deployment is a separate action. */
public final class PricingContinuationCommand {
    static final Path INSTALL=Path.of("/opt/asep/vn-t16-continuation"),CONFIG=Path.of("/etc/asep/vn-t16-continuation/scope.json"),
        OLD=Path.of("/var/lib/asep-vn-t16-recovery/evidence"),ROOT=Path.of("/var/lib/asep-vn-t16-continuation"),
        BASE=Path.of("/opt/asep/vn-t16-recovery/base"),NODE=Path.of("/opt/asep/vn-t16-recovery/node"),
        OPERATOR=Path.of("/var/lib/asep/operator/private");
    static final UUID RUN=UUID.fromString("00000000-0000-4000-8000-000000002001"),HISTORY=UUID.fromString("00000000-0000-4000-8000-000000002002");
    static final String CANDIDATE="f0d98b3e34087e2050aabc39bee24a450674a99b",FINGERPRINT="c447374f76810c91b74fca6bc1725d3469caa100383a571d9838a713e74c7bbd";
    static final Instant POLICY_END=Instant.parse("2000-01-02T10:00:00Z");
    static final Instant EPOCH_THREE_END=Instant.parse("2000-01-02T18:30:00Z");
    static boolean version(long version,long epoch){return epoch>=1&&epoch<=3&&version==epoch+5;}
    record Scope(String jarSha256,ProtectedCandidateController.Job job,Instant expiresAt,String nodeManifestSha256,boolean enabled,boolean loseMrResponse){}
    private PricingContinuationCommand(){}
    static Scope authenticate(long uid,boolean fresh){
        try{
            ProtectedOperatorFiles.hierarchy(CONFIG.getParent(),0);ProtectedOperatorFiles.hierarchy(INSTALL,0);
            var c=JdbcDeliveryLedger.JSON.readValue(ProtectedOperatorFiles.read(CONFIG.getParent(),CONFIG,0,8192,false),Scope.class);
            if(!RestrictedOperatorRuntime.uidsMatch(Files.readString(Path.of("/proc/self/status")),uid,994)&&!(uid==0&&Files.readString(Path.of("/proc/self/status")).matches("(?s).*Uid:\\s+0\\s+0\\s+0\\s+0\\s.*")))throw ProtectedDeliveryRuntime.denied();
            Path jar=INSTALL.resolve("asep-backend.jar");String location=PricingContinuationCommand.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
            if(!location.equals("jar:nested:"+jar+"/!BOOT-INF/classes/!/")&&!location.equals(jar.toUri().toString())||!ControllerEvidenceStore.digest(ProtectedOperatorFiles.read(INSTALL,jar,0,134217728,false)).equals(c.jarSha256()))throw ProtectedDeliveryRuntime.denied();
            validate(c,Clock.systemUTC(),fresh);return c;
        }catch(Exception denied){throw ProtectedDeliveryRuntime.denied();}
    }
    static void validate(Scope c,Clock clock,boolean fresh){
        var j=c.job();Instant now=clock.instant();
        Instant policyEnd=j.policyEpoch()==3?EPOCH_THREE_END:POLICY_END;
        if(!RUN.equals(j.runId())||!j.producerAttemptId().equals(UUID.fromString("00000000-0000-4000-8000-000000002003"))||!version(j.deliveryRunVersion(),j.policyEpoch())||!j.policyId().equals("vn-t16-local-v1")||!j.baseSha().equals(VnT16PricingController.BASE)||!"2f68b57bed2dfc01e73f3e86f40ef0cb9eaa8ea2fbb97c82c075312ab9d0f592".equals(c.nodeManifestSha256())||c.expiresAt()==null||c.expiresAt().isAfter(policyEnd)||fresh&&(!c.enabled()||!c.expiresAt().isAfter(now)||c.expiresAt().isAfter(now.plusSeconds(3600))))throw ProtectedDeliveryRuntime.denied();
    }
    static ControllerEvidenceStore evidence(Scope c,boolean fresh){
        var store=new ControllerEvidenceStore(ROOT.resolve("evidence"),993,c.job().operationId());
        var r=store.request();if(!r.runId().equals(RUN)||!r.candidateCommitSha().equals(CANDIDATE)||!r.ownerGrantId().equals(c.job().grantId())||!r.attemptId().equals(c.job().producerAttemptId())||r.runVersion()!=c.job().deliveryRunVersion()||r.policyEpoch()!=c.job().policyEpoch()||!r.safeCiProfileSha256().equals(c.job().safeCiProfileSha256()))throw ProtectedDeliveryRuntime.denied();
        if(fresh)new TestProjectDeliveryPreparation(store,store,profile(),Clock.systemUTC()).prepare(r);return store;
    }
    static TestProjectDeliveryPreparation.Profile profile(){return new TestProjectDeliveryPreparation.Profile(PricingDeliveryProfile.PROFILE,VnT16PricingController.ORACLE,VnT16PricingController.IMAGE,8,Duration.ofSeconds(300));}
    static GitLabDeliveryAdapter.SendControls controls(TestProjectDeliveryRequest r){
        var c=authenticate(991,true);if(!evidence(c,true).request().equals(r))throw ProtectedDeliveryRuntime.denied();
        return new PricingDeliveryControls(r,io.github.qhung13.asep.integration.VnT16DeliveryFreshness.mounted(r.operationId(),r.bodyHash(),FINGERPRINT),Path.of("/var/lib/asep/executor/private/vn-t16-faults"),c.loseMrResponse());
    }
    public static void main(String[] args){
        String phase="authenticate";
        try{
            if(args.length!=1||!Set.of("check","check-executor","check-operator","check-credentials","init-enrollment","stage-enrollment","prepare","import-request","publish-review","publish-enrollment","once","reconcile").contains(args[0]))throw ProtectedDeliveryRuntime.denied();
            String mode=args[0];long uid=Set.of("import-request","publish-review","publish-enrollment").contains(mode)?0:Set.of("once","reconcile","check-executor","check-credentials").contains(mode)?991:Set.of("check-operator","init-enrollment","stage-enrollment").contains(mode)?992:993;
            var c=authenticate(uid,!mode.equals("reconcile")&&!mode.startsWith("check")&&!mode.equals("init-enrollment"));
            if(mode.equals("init-enrollment")){PricingEnrollmentPublication.initialize(c.job().operationId());return;}
            if(mode.equals("check-executor")){var settings=ProtectedDeliveryRuntime.authenticatePricing("delivery-executor");if(settings.liveWritesEnabled())throw ProtectedDeliveryRuntime.denied();System.out.println("CHECKED: pricing executor identity/pin/profile; live writes disabled");return;}
            if(mode.equals("check-operator")){RestrictedOperatorRuntime.authenticatePricing();System.out.println("CHECKED: protected pricing Owner identity/pin/profile; no credential read or grant issued");return;}
            if(mode.equals("check-credentials")){var settings=ProtectedDeliveryRuntime.authenticatePricing("delivery-executor");if(settings.liveWritesEnabled())throw ProtectedDeliveryRuntime.denied();io.github.qhung13.asep.integration.VnT16GitLabCredentialCheck.run();return;}
            if(mode.equals("check")){System.out.println("CHECKED: protected pricing continuation installation; no evidence, approval or remote operation issued");return;}
            if(mode.equals("prepare")){
                phase="protected-revalidation";
                var controller=controller(c,ROOT.resolve("evidence"));
                var store=controller.prepare(c.job(),HISTORY);if(!store.request().candidateCommitSha().equals(CANDIDATE))throw ProtectedDeliveryRuntime.denied();
                System.out.println("PREPARED: same historical candidate; fresh protected tests; no workflow/grant/remote mutation");return;
            }
            phase="controller-evidence";
            var store=evidence(c,!mode.equals("reconcile"));var r=store.request();
            if(mode.equals("stage-enrollment")){phase="private-enrollment-staging";PricingEnrollmentPublication.stage(store);return;}
            if(mode.equals("publish-enrollment")){phase="protected-enrollment-publication";PricingEnrollmentPublication.publish(store);return;}
            if(mode.equals("import-request")){
                phase="exclusive-private-import";ProtectedOperatorFiles.hierarchy(OPERATOR,992);
                Path target=OPERATOR.resolve("pricing-request-"+r.operationId()+".json");
                exclusive(target,JdbcDeliveryLedger.JSON.writeValueAsBytes(r),0600,992,969);
                System.out.println("IMPORTED: exact private request; no review or delivery grant issued");return;
            }
            if(mode.equals("publish-review")){
                phase="protected-owner-review-publication";
                Path source=OPERATOR.resolve("pricing-review-"+r.operationId()+".json");
                if(((Number)Files.getAttribute(source,"unix:uid",LinkOption.NOFOLLOW_LINKS)).longValue()!=992)throw ProtectedDeliveryRuntime.denied();
                var review=JdbcDeliveryLedger.JSON.readValue(ProtectedOperatorFiles.read(OPERATOR,source,992,4096,true),OwnerApprovalCommand.PricingOwnerReview.class);
                var publication=publication(store,review,Clock.systemUTC());
                exclusive(ROOT.resolve("public/review-"+r.operationId()+".json"),publication,0444,0,0);
                System.out.println("PUBLISHED: exact protected Owner review and controller proof; Go gate still required");return;
            }
            phase="delivery-"+mode;DeliveryRuntimeCommand.execute(mode,r.operationId(),true);
        }catch(Exception blocked){
            String reason=blocked.getClass().getSimpleName();
            String detail=blocked.getMessage();
            if (phase.equals("protected-revalidation") && detail!=null
                    && detail.matches("Pricing continuation stopped at [a-z.-]+ \\([A-Za-z][A-Za-z0-9]*\\)")) {
                reason=detail.substring("Pricing continuation stopped at ".length());
            }
            System.err.println("STOP: pricing continuation at "+phase+" ("+reason+"); retain original operation, query durable status before retry");
            System.exit(1);
        }
    }
    static PricingDeliveryContinuation controller(Scope scope,Path output)throws Exception{
        return controller(OLD,output,scope.nodeManifestSha256());
    }
    static PricingDeliveryContinuation controller(Path history,Path output,String nodeManifest)throws Exception{
        var oracle=new IsolatedPricingVerifier(NODE,nodeManifest,Path.of("/opt/asep/vn-t16-recovery/pricing-oracle.mjs"));
        return new PricingDeliveryContinuation(history,BASE,output,993,(source,request)->{
            try{
                var result=oracle.verify(source);
                var report=VnT16PricingController.parse(result);
                return new ProtectedCandidateController.VerificationReport(report.path("discovered").asInt(),
                    report.path("executed").asInt(),report.path("skipped").asInt(),report.path("failed").asInt(),
                    result.exitCode(),false,ControllerEvidenceStore.digest(result.output()),
                    VnT16PricingController.ORACLE,VnT16PricingController.IMAGE);
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw ProtectedDeliveryRuntime.denied();}
            catch(Exception failed){throw ProtectedDeliveryRuntime.denied();}
        },Clock.systemUTC());
    }
    static byte[] publication(ControllerEvidenceStore store,OwnerApprovalCommand.PricingOwnerReview o,Clock clock)throws Exception {
        var r=store.request();var shape=PricingDeliveryProfile.inspect(r,store);var v=store.verification(r.verificationReceiptId());
        verifyReview(r,v,o,clock);
        var old=JdbcDeliveryLedger.JSON.readValue(ProtectedOperatorFiles.read(OLD.resolve(RUN.toString()),OLD.resolve(RUN+"/evidence.json"),993,16384,false),VnT16PricingController.Evidence.class);
        return publication(r,store.seal(r.sealReceiptId()),v,o,old,shape);
    }
    static void verifyReview(TestProjectDeliveryRequest r,TestProjectDeliveryPreparation.Verification v,
            OwnerApprovalCommand.PricingOwnerReview o,Clock clock) {
        if(!o.schema().equals("asep.vn-t16.owner-pricing-review.v1")||!o.requestHash().equals(r.bodyHash())||!o.rubric().equals("asep.vn-t16.pricing-owner-review.v1")||o.reviewerUid()!=992||!o.principal().equals("asep_owner_fixture")||o.reviewedAt().isBefore(v.issuedAt())||o.reviewedAt().isAfter(clock.instant())||!o.checks().equals(List.of("exact-candidate-and-scope","percentage-arithmetic","input-guards-preserved","protected-tests","security-and-authority-boundaries")))throw ProtectedDeliveryRuntime.denied();
    }
    static byte[] publication(TestProjectDeliveryRequest r,TestProjectDeliveryPreparation.Seal seal,TestProjectDeliveryPreparation.Verification v,OwnerApprovalCommand.PricingOwnerReview o,VnT16PricingController.Evidence old,PricingDeliveryProfile.Objects shape)throws Exception {
        var proof=Map.of("schema","asep.vn-t16.pricing-continuation.v1","historicalEvidenceId",old.evidenceId(),"historicalManifestSha256",old.candidate().manifestSha256(),"sourceFingerprint",old.candidate().sourceFingerprint(),"blobSha",shape.blob(),"contentSha256",ControllerEvidenceStore.digest(shape.source()),"request",r,"seal",seal,"verification",v,"ownerReview",o);
        var fields=new ArrayList<>(List.of(o.schema(),o.requestHash(),o.rubric(),o.principal(),Long.toString(o.reviewerUid()),Long.toString(o.reviewedAt().getEpochSecond()),Integer.toString(o.reviewedAt().getNano())));fields.addAll(o.checks());
        return JdbcDeliveryLedger.JSON.writeValueAsBytes(Map.of("schema","asep.vn-t16.protected-review-publication.v1","proof",proof,"sourceOwnerUid",992,"decisionSha256",DeliveryIntent.hash(fields)));
    }
    static void exclusive(Path p,byte[] bytes,int mode,int uid,int gid)throws Exception {
        ProtectedOperatorFiles.hierarchy(p.getParent(),uid);
        createExclusiveFile(p,bytes,mode,uid,gid);
        try(var dir=java.nio.channels.FileChannel.open(p.getParent(),StandardOpenOption.READ)){dir.force(true);}
    }
    static void createExclusiveFile(Path p,byte[] bytes,int mode,int uid,int gid)throws Exception {
        if (mode != 0600 && mode != 0444) throw new IllegalArgumentException("Unsupported review file mode");
        var privatePermissions=java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
        try(var file=java.nio.channels.FileChannel.open(p,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(privatePermissions))){
            var buffer=java.nio.ByteBuffer.wrap(bytes);
            while(buffer.hasRemaining())file.write(buffer);
            // The Unix attribute provider requires Integer values for UID and GID.
            Files.setAttribute(p,"unix:gid",gid,LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(p,"unix:uid",uid,LinkOption.NOFOLLOW_LINKS);
            // Publish the intended mode only after writing the complete bytes. Creation alone is masked by umask.
            Files.setAttribute(p,"unix:mode",mode,LinkOption.NOFOLLOW_LINKS);
            file.force(true);
        }
    }
}
