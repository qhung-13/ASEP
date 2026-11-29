package io.github.qhung13.asep.codedelivery;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Explicit installed command. No default worker, HTTP agent endpoint or startup
 * property enables it. `check` authenticates installation without reading secrets
 * or making network calls. Actual invocation/install/permit is NOT authorized by
 * adding this code. `reconcile` never reads the write credential or sends a POST
 * to GitLab, including after authority/grant expiry or revocation.
 */
public final class DeliveryRuntimeCommand {
    private DeliveryRuntimeCommand(){}
    record CancelJob(UUID runId,long expectedRunVersion){}
    record ControllerJob(UUID operationId,UUID grantId,String policyId,long policyEpoch,String baseSha,String safeCiProfileSha256){}
    public static void main(String[] args){
        try{
            if(args.length==2&&args[0].equals("check")){
                var c=ProtectedDeliveryRuntime.authenticate(args[1]);
                System.out.println("Protected installation authenticated; live writes "+(c.liveWritesEnabled()?"require per-operation enrollment and every gate":"disabled"));return;
            }
            if(args.length!=2||!Set.of("prepare","cancel","once","reconcile").contains(args[0]))throw ProtectedDeliveryRuntime.denied();
            if(args[0].equals("cancel")){
                var c=ProtectedDeliveryRuntime.authenticate("candidate-controller");var job=JdbcDeliveryLedger.JSON.readValue(ProtectedDeliveryRuntime.file(Path.of(args[1]),0,4096,false),CancelJob.class);
                try(var go=new GoDeliveryMessages(URI.create(c.goOrigin()),ProtectedDeliveryRuntime.identity(c),c.goServerCertificateSha256(),Duration.ofSeconds(5))){go.cancel(job.runId(),job.expectedRunVersion());}return;
            }
            if(args[0].equals("prepare")){
                var c=ProtectedDeliveryRuntime.authenticate("candidate-controller");Path jobPath=Path.of(args[1]);
                // Root imports/reviews the job. Agent-writable request files never enter this command.
                var job=JdbcDeliveryLedger.JSON.readValue(ProtectedDeliveryRuntime.file(jobPath,0,4096,false),ControllerJob.class);
                var identity=ProtectedDeliveryRuntime.identity(c);
                try(var go=new GoDeliveryMessages(URI.create(c.goOrigin()),identity,c.goServerCertificateSha256(),Duration.ofSeconds(5))){
                    ProtectedOperatorFiles.hierarchy(c.baseObjectsRoot(),0);
                    TestProjectDeliveryPreparation.Artifacts base=(type,sha,limit)->{
                        if(type==null||sha==null||!sha.matches("[0-9a-f]{40}")||limit<1||limit>1048576)throw ProtectedDeliveryRuntime.denied();
                        Path object=c.baseObjectsRoot().resolve(type.name().toLowerCase(java.util.Locale.ROOT)).resolve(sha);
                        return ProtectedOperatorFiles.read(c.baseObjectsRoot(),object,0,limit,false);
                    };
                    ProtectedOperatorFiles.hierarchy(c.verifierJobsRoot(),c.controllerUid());
                    var verifier=new IsolatedProbeVerifier(ProtectedDeliveryRuntime.JAR,c.harnessSha256(),c.imageSha256(),Duration.ofSeconds(30),c.verifierJobsRoot(),c.controllerUid());
                    verifier.recoverOwnedJobs();
                    var controller=new ProtectedCandidateController(c.evidenceRoot(),c.controllerUid(),c.profile(),base,verifier,Clock.systemUTC());
                    var store=new ControllerDeliveryFlow(go,controller).prepare(job.operationId(),job.grantId(),job.policyId(),job.policyEpoch(),job.baseSha(),job.safeCiProfileSha256());
                    System.out.println(JdbcDeliveryLedger.JSON.writeValueAsString(store.request()));
                }return;
            }
            execute(args[0],UUID.fromString(args[1]));
        }catch(Exception denied){System.err.println("Protected delivery unavailable or denied; retain durable facts and use read-only reconciliation after uncertainty.");System.exit(1);}
    }
    private static void execute(String mode,UUID operation)throws Exception{execute(mode,operation,false);}
    static void execute(String mode,UUID operation,boolean pricing)throws Exception{
        var c=pricing?ProtectedDeliveryRuntime.authenticatePricing("delivery-executor"):ProtectedDeliveryRuntime.authenticate("delivery-executor");boolean mutation=mode.equals("once");
        if(mutation&&!c.liveWritesEnabled())throw ProtectedDeliveryRuntime.denied(); // Before all secret/network access.
        var store=new ControllerEvidenceStore(c.evidenceRoot(),c.controllerUid(),operation);var request=store.request();
        run(c,mutation,pricing,store,request,c.enrollmentRoot(),
            pricing&&mutation?PricingContinuationCommand.controls(request):GitLabDeliveryAdapter.SendControls.NONE,null);
    }
    static void executeSuccessor(TestProjectDeliveryRequest original,PricingDeliverySuccessor successor,
            ControllerEvidenceStore store,Path enrollment,PricingDeliveryControls controls)throws Exception{
        var c=ProtectedDeliveryRuntime.authenticatePricing("delivery-executor");
        if(!c.liveWritesEnabled())throw ProtectedDeliveryRuntime.denied();
        run(c,true,true,store,original,enrollment,controls,successor);
    }
    static void executeAsep48(String mode,ControllerEvidenceStore store,java.time.Instant cutoff)throws Exception{
        executeAsep48(mode,store,cutoff,URI.create("https://gitlab.com"),()->Asep48DeliveryCommand.controls(store));
    }
    static void executeAsep48(String mode,ControllerEvidenceStore store,java.time.Instant cutoff,URI origin,
            java.util.function.Supplier<GitLabDeliveryAdapter.SendControls> controls)throws Exception{
        var c=ProtectedDeliveryRuntime.authenticateAsep48();
        boolean mutation=mode.equals("once");
        if ((!mutation&&!mode.equals("reconcile")) || mutation!=c.liveWritesEnabled()
                || mutation&&!cutoff.isAfter(Clock.systemUTC().instant())) throw ProtectedDeliveryRuntime.denied();
        if (mutation) Asep48DeliveryCommand.reserveOnce(store.request());
        run(c,mutation,true,store,store.request(),c.enrollmentRoot(),
                mutation?controls.get():GitLabDeliveryAdapter.SendControls.NONE,null,origin);
    }
    private static void run(ProtectedDeliveryRuntime.Settings c,boolean mutation,boolean pricing,
            ControllerEvidenceStore store,TestProjectDeliveryRequest original,Path enrollment,
            GitLabDeliveryAdapter.SendControls controls,PricingDeliverySuccessor successor)throws Exception{
        run(c,mutation,pricing,store,original,enrollment,controls,successor,URI.create("https://gitlab.com"));
    }
    static void run(ProtectedDeliveryRuntime.Settings c,boolean mutation,boolean pricing,
            ControllerEvidenceStore store,TestProjectDeliveryRequest original,Path enrollment,
            GitLabDeliveryAdapter.SendControls controls,PricingDeliverySuccessor successor,URI origin)throws Exception{
        UUID operation=original.operationId();
        var identity=ProtectedDeliveryRuntime.identity(c);var database=ProtectedDeliveryRuntime.database(c);
        Clock clock=Clock.systemUTC();
        String successorHash=successor==null?null:successor.bodyHash();
        try(var authority=new GoDeliveryAuthoritySource(URI.create(c.goOrigin()),operation,identity,c.goServerCertificateSha256(),Duration.ofSeconds(5),successorHash);
            var go=new GoDeliveryMessages(URI.create(c.goOrigin()),identity,c.goServerCertificateSha256(),Duration.ofSeconds(5))){
            var owner=new TestProjectOwnerGrantVerifier(new JdbcOwnerGrantSource(database),clock);
            var policy=new TestProjectCurrentPolicyVerifier(authority,clock,Duration.ofSeconds(10));
            var history=pricing?new JdbcPricingSuccessor(database,"asep_owner_fixture",clock):null;
            var credentials=new ProtectedDeliveryExecutor.Credentials(){
                public String read(String digest){return ProtectedDeliveryRuntime.credential(c.readCredential(),c.serviceUid(),digest);}
                public String write(String digest){return ProtectedDeliveryRuntime.credential(c.writeCredential(),c.serviceUid(),digest);}
            };
            var channel=new DeliveryMessagePump.Channel(){
                public DeliveryIntentInbox.Envelope claim(){return go.claim(operation);}
                public void acknowledge(UUID id,String hash,UUID token){go.acknowledge(id,hash,token);}
                public void outcome(TestProjectDeliveryRecord.Callback callback){
                    go.outcome(callback,history==null?null:history.callbackSuccessor(callback));
                }
            };
            var context=new ProtectedDeliveryExecutor.Context(store,c.profile(),new ProtectedDeliveryEnrollment(enrollment,clock),
                    credentials,database,successor==null?new TestProjectTrustedEvidenceComposite(owner,policy):policy,channel,origin,clock,controls);
            try(var executor=successor==null?ProtectedDeliveryExecutor.open(context,mutation,c.liveWritesEnabled())
                    :ProtectedDeliveryExecutor.openSuccessor(context,c.liveWritesEnabled(),original,successor,"asep_owner_fixture")){
                var result=executor.run();executor.publishOutcomes();
                System.out.println(JdbcDeliveryLedger.JSON.writeValueAsString(Map.of("operationId",operation,"revision",result.revision(),"push",result.push(),"mergeRequest",result.mergeRequest(),"knownMrIids",result.knownMrIids(),"residualRace",result.residualRace(),"exactRemoteCandidateObserved",result.exactRemoteCandidateObserved(),"workflowAcceptance","inspect authenticated Go outcome")));
            }
        }
    }
}
