package io.github.qhung13.asep.codedelivery;

import io.github.qhung13.asep.integration.VnT16DeliveryFreshness;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Explicit protected entrypoint for the one pending pricing operation. */
public final class PricingSuccessorCommand {
    private static final Path ROOT=PricingContinuationCommand.ROOT.resolve("successor");
    static final Path EVIDENCE=ROOT.resolve("evidence");
    private static final Path ENROLLMENT=ROOT.resolve("enrollment");
    private static final Path PUBLIC=ROOT.resolve("public");
    private static final Path PUBLICATION=PUBLIC.resolve("successor.json");
    private static final Path CONFIG=PricingContinuationCommand.CONFIG.resolveSibling("successor.json");
    private static final String SCHEMA="asep.vn-t16.protected-successor-publication.v1";
    private static final Clock CLOCK=Clock.systemUTC();
    private record Scope(UUID operationId,UUID runId,String originalRequestHash,String candidateSha,Instant previousExpiry,
        long epoch,Instant startsAt,Instant expiresAt,long ledgerRevision,UUID grantId){}

    private static Path operatorSlot(UUID operation){
        return PricingContinuationCommand.OPERATOR.resolve("review/vn-t16-successor-"+operation);
    }
    static Path operatorRequest(UUID operation){
        return operatorSlot(operation).resolve("request.json");
    }
    private static Scope scope(TestProjectDeliveryRequest original){
        var c=JdbcDeliveryLedger.JSON.readValue(ProtectedDeliveryRuntime.file(CONFIG,0,4096,false),Scope.class);
        if(!original.operationId().equals(c.operationId())||!original.runId().equals(c.runId())
            ||!original.bodyHash().equals(c.originalRequestHash())||!original.candidateCommitSha().equals(c.candidateSha())
            ||c.epoch()-1!=original.policyEpoch()||c.ledgerRevision()<2||c.grantId()==null
            ||c.grantId().equals(original.ownerGrantId())||c.startsAt()==null||c.expiresAt()==null
            ||!c.previousExpiry().equals(PricingContinuationCommand.EPOCH_THREE_END)||!c.startsAt().isAfter(c.previousExpiry())
            ||!c.expiresAt().isAfter(c.startsAt())||c.expiresAt().isAfter(c.startsAt().plusSeconds(5400)))throw ProtectedDeliveryRuntime.denied();
        return c;
    }
    public static void main(String[] args){
        String phase="authenticate";
        try{
            if(args.length!=1)throw ProtectedDeliveryRuntime.denied();
            String step=args[0];
            long uid=switch(step){
                case "check","prepare"->993;
                case "initialize","stage-enrollment","approve"->992;
                case "import-request","publish-enrollment","publish-review"->0;
                case "once","check-credentials","recheck-credentials"->991;
                default->throw ProtectedDeliveryRuntime.denied();
            };
            var installed=PricingContinuationCommand.authenticate(uid,false);
            var original=PricingContinuationCommand.evidence(installed,false).request();
            var scope=scope(original);
            Path input=operatorSlot(original.operationId());
            if(step.equals("check")){System.out.println("CHECKED: pinned successor scope and original controller request; no evidence or grant issued");return;}
            if(step.equals("initialize")){PricingEnrollmentPublication.initialize(input);return;}
            if(step.equals("check-credentials")||step.equals("recheck-credentials")){
                if(ProtectedDeliveryRuntime.authenticatePricing("delivery-executor").liveWritesEnabled())throw ProtectedDeliveryRuntime.denied();
                io.github.qhung13.asep.integration.VnT16GitLabCredentialCheck.runSuccessor(
                    scope.startsAt(),scope.expiresAt(),step.equals("recheck-credentials"));
                return;
            }
            if(CLOCK.instant().isBefore(scope.startsAt())||!scope.expiresAt().isAfter(CLOCK.instant()))throw ProtectedDeliveryRuntime.denied();
            phase=step;
            if(step.equals("prepare")){
                phase="prepare-verifier";
                var controller=PricingContinuationCommand.controller(installed,EVIDENCE);
                phase="prepare-evidence";
                var job=new ProtectedCandidateController.Job(original.operationId(),original.runId(),original.attemptId(),
                    original.runVersion(),scope.grantId(),original.policyId(),scope.epoch(),original.baseSha(),original.safeCiProfileSha256());
                var prepared=controller.prepareSuccessor(job,PricingContinuationCommand.HISTORY,original);
                if(!scope.candidateSha().equals(prepared.request().candidateCommitSha()))throw ProtectedDeliveryRuntime.denied();
                System.out.println("PREPARED: protected fresh evidence for the same candidate");
                return;
            }
            var store=new ControllerEvidenceStore(EVIDENCE,993,original.operationId());
            var request=store.request();
            var preparation=new TestProjectDeliveryPreparation(store,store,PricingContinuationCommand.profile(),CLOCK);
            preparation.prepare(request);
            if(!request.ownerGrantId().equals(scope.grantId())||request.policyEpoch()!=scope.epoch())throw ProtectedDeliveryRuntime.denied();
            switch(step){
                case "import-request"->PricingContinuationCommand.exclusive(operatorRequest(original.operationId()),
                    JdbcDeliveryLedger.JSON.writeValueAsBytes(request),0600,992,969);
                case "stage-enrollment"->PricingEnrollmentPublication.stage(store,input);
                case "publish-enrollment"->PricingEnrollmentPublication.publish(store,input,ENROLLMENT);
                case "publish-review"->publish(scope,original,store,input);
                case "approve"->OwnerApprovalCommand.approveSuccessor(load(scope,original,request),preparation);
                case "once"->{
                    var successor=load(scope,original,request);
                    var freshness=VnT16DeliveryFreshness.mounted(original.operationId(),successor.bodyHash(),PricingContinuationCommand.FINGERPRINT);
                    var controls=new PricingDeliveryControls(original,freshness,Path.of("/var/lib/asep/executor/private/vn-t16-faults"),true);
                    DeliveryRuntimeCommand.executeSuccessor(original,successor,store,ENROLLMENT,controls);
                }
                default->throw ProtectedDeliveryRuntime.denied();
            }
        }catch(Exception denied){
            String reason=denied.getClass().getSimpleName();
            String detail=denied.getMessage();
            if(phase.equals("prepare-evidence")&&detail!=null
                    &&detail.matches("Pricing continuation stopped at [a-z.-]+ \\([A-Za-z][A-Za-z0-9]*\\)")){
                reason=detail.substring("Pricing continuation stopped at ".length());
            }
            System.err.println("STOP successor "+phase+" ("+reason+"); preserve all attempts and query durable status");
            System.exit(1);
        }
    }
    private static void publish(Scope scope,TestProjectDeliveryRequest original,ControllerEvidenceStore store,Path input)throws Exception{
        var request=store.request();
        Path review=input.resolve("pricing-review-"+original.operationId()+".json");
        if(((Number)Files.getAttribute(review,"unix:uid",LinkOption.NOFOLLOW_LINKS)).longValue()!=992)
            throw ProtectedDeliveryRuntime.denied();
        var decision=JdbcDeliveryLedger.JSON.readValue(ProtectedOperatorFiles.read(input,review,992,4096,true),
            OwnerApprovalCommand.PricingOwnerReview.class);
        var reviewed=JdbcDeliveryLedger.JSON.readTree(PricingContinuationCommand.publication(store,decision,CLOCK));
        byte[] permitBytes=ProtectedDeliveryRuntime.file(ENROLLMENT.resolve(original.operationId()+".json"),0,16384,false);
        String permitSha=ControllerEvidenceStore.digest(permitBytes);
        var permit=new ProtectedDeliveryEnrollment(ENROLLMENT,CLOCK).require(request,permitSha);
        Instant expiry=List.of(scope.expiresAt(),permit.expiresAt(),permit.credentialExpiresAt(),
            store.seal(request.sealReceiptId()).expiresAt(),store.verification(request.verificationReceiptId()).expiresAt())
            .stream().min(Comparator.naturalOrder()).orElseThrow();
        String reviewSha=reviewed.get("decisionSha256").asString();
        var successor=new PricingDeliverySuccessor(scope.originalRequestHash(),scope.ledgerRevision(),request,permitSha,reviewSha,expiry);
        successor.requireIdentity(original);
        successor.requireCurrent(CLOCK);
        PricingContinuationCommand.exclusive(PUBLICATION,JdbcDeliveryLedger.JSON.writeValueAsBytes(Map.of(
            "schema",SCHEMA,"successor",successor,"proof",reviewed.get("proof"),"sourceOwnerUid",992)),0444,0,0);
        System.out.println("PUBLISHED successor "+successor.bodyHash()+"; personal approval is pending");
    }
    private static PricingDeliverySuccessor load(Scope scope,TestProjectDeliveryRequest original,TestProjectDeliveryRequest fresh){
        var node=JdbcDeliveryLedger.JSON.readTree(ProtectedDeliveryRuntime.file(PUBLICATION,0,32768,false));
        if(!SCHEMA.equals(node.get("schema").asString())||node.get("sourceOwnerUid").asInt()!=992)throw ProtectedDeliveryRuntime.denied();
        var successor=JdbcDeliveryLedger.JSON.treeToValue(node.get("successor"),PricingDeliverySuccessor.class);
        successor.requireIdentity(original);
        successor.requireCurrent(CLOCK);
        if(!successor.request().equals(fresh)||successor.ledgerRevision()!=scope.ledgerRevision()
            ||successor.expiresAt().isAfter(scope.expiresAt()))throw ProtectedDeliveryRuntime.denied();
        new ProtectedDeliveryEnrollment(ENROLLMENT,CLOCK).require(fresh,successor.enrollmentSha256());
        return successor;
    }
}
