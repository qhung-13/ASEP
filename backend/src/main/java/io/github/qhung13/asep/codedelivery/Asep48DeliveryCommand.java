package io.github.qhung13.asep.codedelivery;

import io.github.qhung13.asep.integration.Asep48Scope;
import io.github.qhung13.asep.integration.VnT16DeliveryFreshness;
import io.github.qhung13.asep.integration.VnT16ExecutionInput;
import io.github.qhung13.asep.integration.VnT16GitLabCredentialCheck;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Protected first delivery for one independent MVP acceptance run. */
public final class Asep48DeliveryCommand {
    static final String GO_ORIGIN = "https://127.0.0.1:9446";
    static final Path CANDIDATE = Asep48Scope.STATE.resolve("candidate");
    static final Path EVIDENCE = Asep48Scope.STATE.resolve("evidence");
    static final Path ENROLLMENT = Asep48Scope.STATE.resolve("enrollment");
    static final Path PUBLICATION = Asep48Scope.STATE.resolve("public/review.json");
    static final Path CREDENTIALS = Asep48Scope.STATE.resolve("credentials");
    static final Path INPUT = PricingContinuationCommand.OPERATOR.resolve("review/mvp-asep48");
    static final Path REQUEST = INPUT.resolve("request.json");
    private static final String NODE_MANIFEST = "2f68b57bed2dfc01e73f3e86f40ef0cb9eaa8ea2fbb97c82c075312ab9d0f592";
    private static final String SAFE_CI_PROFILE = "9934b5af46b56fe7512683b7e97679a373a1b8d691b9ef6a5dced7f5d83540dc";
    private record Settings(String jarSha256, Instant startsAt, Instant expiresAt) {}

    private Asep48DeliveryCommand() {}

    private static Settings authenticate(String mode) throws Exception {
        int uid = switch (mode) {
            case "prepare" -> 993;
            case "initialize", "stage-enrollment", "review", "approve" -> 992;
            case "once", "reconcile", "observe-ci", "check-executor", "check-credentials" -> 991;
            case "import-request", "publish-enrollment", "publish-review" -> 0;
            default -> throw denied();
        };
        String status = Files.readString(Path.of("/proc/self/status"));
        if (uid == 0 ? !status.lines().anyMatch(line -> line.matches("Uid:\\s+0\\s+0\\s+0\\s+0\\s*"))
                : !RestrictedOperatorRuntime.uidsMatch(status,uid,994)) throw denied();
        var config = Asep48Scope.CONFIG.resolve("scope.json");
        var jar = Asep48Scope.INSTALL.resolve("asep-backend.jar");
        var settings = JdbcDeliveryLedger.JSON.readValue(ProtectedDeliveryRuntime.file(config,0,4096,false),Settings.class);
        String location = Asep48DeliveryCommand.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        if ((!location.equals("jar:nested:"+jar+"/!BOOT-INF/classes/!/") && !location.equals(jar.toUri().toString()))
                || !ControllerEvidenceStore.digest(ProtectedDeliveryRuntime.file(jar,0,134217728,false)).equals(settings.jarSha256())
                || settings.startsAt()==null || settings.expiresAt()==null
                || !settings.expiresAt().isAfter(settings.startsAt())
                || settings.expiresAt().isAfter(settings.startsAt().plusSeconds(3600))) throw denied();
        Instant now = Instant.now();
        if (!mode.equals("initialize") && !mode.startsWith("check-") && !mode.equals("reconcile") && !mode.equals("observe-ci")
                && (now.isBefore(settings.startsAt()) || !settings.expiresAt().isAfter(now))) throw denied();
        return settings;
    }

    public static void main(String[] args) {
        String phase = "installation";
        try {
            if (args.length!=1) throw denied();
            var mode=args[0];
            var settings=authenticate(mode);
            switch (mode) {
                case "initialize" -> PricingEnrollmentPublication.initialize(INPUT);
                case "check-executor" -> {
                    if(ProtectedDeliveryRuntime.authenticateAsep48().liveWritesEnabled())throw denied();
                    System.out.println("READY FIXTURE-48 executor with writer disabled");
                }
                case "check-credentials" -> {
                    if(ProtectedDeliveryRuntime.authenticateAsep48().liveWritesEnabled())throw denied();
                    VnT16GitLabCredentialCheck.runAsep48(settings.startsAt(),settings.expiresAt());
                }
                case "prepare" -> {phase="candidate and durable run";prepare();}
                default -> {
                    phase=mode;
                    var store=evidence();
                    var request=store.request();
                    if (!mode.equals("reconcile") && !mode.equals("observe-ci")) preparation(store).prepare(request);
                    switch (mode) {
                        case "import-request" -> PricingContinuationCommand.exclusive(REQUEST,
                                JdbcDeliveryLedger.JSON.writeValueAsBytes(request),0600,992,969);
                        case "stage-enrollment" -> PricingEnrollmentPublication.stage(store,INPUT);
                        case "publish-enrollment" -> PricingEnrollmentPublication.publish(store,INPUT,ENROLLMENT,CREDENTIALS);
                        case "review", "approve" -> OwnerApprovalCommand.main(new String[]{mode+"-asep48",REQUEST.toString(),"120"});
                        case "publish-review" -> publishReview(store);
                        case "once", "reconcile" -> DeliveryRuntimeCommand.executeAsep48(mode,store,settings.expiresAt());
                        case "observe-ci" -> observeCi(request);
                        default -> throw denied();
                    }
                }
            }
        } catch (Exception failure) {
            String reason=failure.getClass().getSimpleName();
            String detail=failure.getMessage();
            if (phase.equals("candidate and durable run") && detail!=null
                    && detail.matches("Pricing continuation stopped at [a-z.-]+ \\([A-Za-z][A-Za-z0-9]*\\)")) {
                reason=detail;
            }
            System.err.println("FIXTURE-48 denied during "+phase+" ("+reason+")");
            System.exit(1);
        }
    }

    private static void prepare() throws Exception {
        var status=VnT16ExecutionInput.exchange(Asep48Scope.SOCKET,Map.of("action","status"));
        if (!"REVIEWING".equals(status.path("state").asString())||status.path("version").asLong()!=5) throw denied();
        UUID run=UUID.fromString(status.path("runId").asString());
        var old=historical(run);
        if (!old.candidate().sourceFingerprint().equals(status.path("fingerprint").asString())) throw denied();
        var job=new ProtectedCandidateController.Job(Asep48Scope.OPERATION,run,old.candidate().attemptId(),6,
                Asep48Scope.GRANT,Asep48Scope.POLICY,1,VnT16PricingController.BASE,SAFE_CI_PROFILE);
        var store=PricingContinuationCommand.controller(CANDIDATE,EVIDENCE,NODE_MANIFEST).prepare(job,old.evidenceId());
        System.out.println("PREPARED "+store.request().bodyHash());
    }

    static ControllerEvidenceStore evidence() {
        var store=new ControllerEvidenceStore(EVIDENCE,993,Asep48Scope.OPERATION);
        var r=store.request();
        if (!r.operationId().equals(Asep48Scope.OPERATION)||!r.ownerGrantId().equals(Asep48Scope.GRANT)
                ||!r.policyId().equals(Asep48Scope.POLICY)||r.policyEpoch()!=1||r.runVersion()!=6
                ||!r.baseSha().equals(VnT16PricingController.BASE)||!r.expectedTargetSha().equals(VnT16PricingController.BASE)
                ||!r.safeCiProfileSha256().equals(SAFE_CI_PROFILE)) throw denied();
        return store;
    }

    static Instant approvalDeadline(ControllerEvidenceStore store) throws Exception {
        var settings=authenticate("approve");
        var permit=new ProtectedDeliveryEnrollment(ENROLLMENT,Clock.systemUTC()).require(store.request());
        byte[] body=ProtectedDeliveryRuntime.file(PUBLICATION,0,32768,false);
        var proof=JdbcDeliveryLedger.JSON.readTree(body);
        if (proof.path("sourceOwnerUid").asInt()!=992 || !"asep.vn-t16.protected-review-publication.v1".equals(proof.path("schema").asString())
                || !JdbcDeliveryLedger.JSON.treeToValue(proof.path("proof").path("request"),TestProjectDeliveryRequest.class).equals(store.request())) throw denied();
        return permit.expiresAt().isBefore(settings.expiresAt())?permit.expiresAt():settings.expiresAt();
    }

    static String fingerprint(ControllerEvidenceStore store) {
        // Root publication is separately checked by Go against its durable candidate evidence.
        var proof=JdbcDeliveryLedger.JSON.readTree(ProtectedDeliveryRuntime.file(PUBLICATION,0,32768,false)).path("proof");
        var request=JdbcDeliveryLedger.JSON.treeToValue(proof.path("request"),TestProjectDeliveryRequest.class);
        var fingerprint=proof.path("sourceFingerprint").asString();
        if(!store.request().equals(request)||!fingerprint.matches("[0-9a-f]{64}"))throw denied();
        return fingerprint;
    }

    private static void publishReview(ControllerEvidenceStore store) throws Exception {
        var request=store.request();
        Path path=INPUT.resolve("pricing-review-"+request.operationId()+".json");
        if(((Number)Files.getAttribute(path,"unix:uid",LinkOption.NOFOLLOW_LINKS)).longValue()!=992)throw denied();
        var review=JdbcDeliveryLedger.JSON.readValue(ProtectedDeliveryRuntime.file(path,992,4096,true),OwnerApprovalCommand.PricingOwnerReview.class);
        var seal=store.seal(request.sealReceiptId());var verification=store.verification(request.verificationReceiptId());
        PricingContinuationCommand.verifyReview(request,verification,review,Clock.systemUTC());
        var old=historical(request.runId());
        if(!old.candidate().attemptId().equals(request.attemptId())||!old.candidate().commitSha().equals(request.candidateCommitSha())
                ||!old.candidate().treeSha().equals(request.candidateTreeSha()))throw denied();
        var publication=PricingContinuationCommand.publication(request,seal,verification,review,old,PricingDeliveryProfile.inspect(request,store));
        PricingContinuationCommand.exclusive(PUBLICATION,publication,0444,0,0);
    }

    private static VnT16PricingController.Evidence historical(UUID run) {
        var old=JdbcDeliveryLedger.JSON.readValue(ProtectedDeliveryRuntime.file(CANDIDATE.resolve(run.toString()).resolve("evidence.json"),993,16384,false),VnT16PricingController.Evidence.class);
        if(!old.candidate().runId().equals(run)||!old.candidate().policyId().equals(Asep48Scope.POLICY)
                ||old.candidate().policyEpoch()!=1||!old.candidate().baseSha().equals(VnT16PricingController.BASE))throw denied();
        return old;
    }

    static TestProjectDeliveryPreparation preparation(ControllerEvidenceStore store){
        return new TestProjectDeliveryPreparation(store,store,PricingContinuationCommand.profile(),Clock.systemUTC());
    }

    static PricingDeliveryControls controls(ControllerEvidenceStore store){
        var r=store.request();
        return new PricingDeliveryControls(r,VnT16DeliveryFreshness.mountedAsep48(r.bodyHash(),fingerprint(store)),
                Asep48Scope.STATE.resolve("faults"),true);
    }
    static void reserveOnce(TestProjectDeliveryRequest request)throws Exception{
        var root=Asep48Scope.STATE.resolve("faults");
        ProtectedOperatorFiles.hierarchy(root,991);
        ProtectedOperatorFiles.directory(root,991,true);
        ProtectedCandidateController.write(root.resolve("send-attempt.json"),JdbcDeliveryLedger.JSON.writeValueAsBytes(
                Map.of("operationId",request.operationId(),"requestHash",request.bodyHash(),"startedAt",Instant.now())));
        try(var dir=java.nio.channels.FileChannel.open(root,java.nio.file.StandardOpenOption.READ)){dir.force(true);}
    }

    private static void observeCi(TestProjectDeliveryRequest request){
        var c=ProtectedDeliveryRuntime.authenticateAsep48();
        if(c.liveWritesEnabled())throw denied();
        var observed=new JdbcTestProjectDeliveryLedger(ProtectedDeliveryRuntime.database(c)).find(request.operationId());
        if(!observed.request().equals(request)||!observed.exactRemoteCandidateObserved()||observed.knownMrIids().size()!=1) throw denied();
        var view=new WorkflowDashboard.Delivery(request.runId(),request.operationId(),request.projectId(),
                request.sourceBranch(),request.targetBranch(),request.candidateCommitSha(),observed.push(),
                observed.mergeRequest(),observed.residualRace(),observed.revision(),observed.knownMrIids().iterator().next());
        var token=ProtectedDeliveryRuntime.credential(c.readCredential(),c.serviceUid(),null);
        try(var reads=DeliveryHttpTransport.dashboardReader(java.net.URI.create("https://gitlab.com"),
                java.time.Duration.ofSeconds(5),path->Map.of("PRIVATE-TOKEN",token))){
            var snapshot=new WorkflowDashboardGitLab(reads,Clock.systemUTC()).read(view);
            System.out.println(JdbcDeliveryLedger.JSON.writeValueAsString(Map.of("candidateSha",request.candidateCommitSha(),
                    "mrIid",view.mrIid(),"ci",snapshot.ci(),"humanMerge",snapshot.humanMerge())));
        }
    }

    private static IllegalStateException denied(){return ProtectedDeliveryRuntime.denied();}
}
