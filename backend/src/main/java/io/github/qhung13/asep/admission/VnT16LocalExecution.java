package io.github.qhung13.asep.admission;

import io.github.qhung13.asep.integration.VnT16ExecutionInput;
import io.github.qhung13.asep.integration.Asep48Scope;

import io.github.qhung13.asep.codedelivery.IsolatedPricingVerifier;
import io.github.qhung13.asep.codedelivery.VnT16PricingController;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One fresh, protected, continuous read-to-verification window. No delivery,
 * agent approval, automatic correction or automatic retry is implemented here. */
public final class VnT16LocalExecution {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    @FunctionalInterface interface Authority { JsonNode call(Map<String,Object> request) throws Exception; }
    @FunctionalInterface interface Model { JsonNode call(String stage, Path payload, Duration remaining) throws Exception; }
    @FunctionalInterface interface Candidate { VnT16PricingController.Evidence seal(UUID run,UUID attempt,UUID task,long version,String fingerprint,String expression,java.util.List<VnT16PricingController.Usage> usage) throws Exception; }
    private VnT16LocalExecution(){}
    static void installationCheck(Path runtime)throws Exception{installationCheck(runtime,false);}
    static void installationCheck(Path runtime,boolean asep48)throws Exception{
        var config=authenticate(asep48);
        if(asep48)VnT16ExecutionInput.checkAsep48(runtime);else VnT16ExecutionInput.check(runtime);
        Path install=Path.of("/opt/asep/vn-t16-recovery");
        var verifier=new IsolatedPricingVerifier(install.resolve("node"),config.nodeManifestSha256(),install.resolve("pricing-oracle.mjs"));
        new VnT16PricingController(install.resolve("base"),evidence(asep48),config.serviceUid(),java.time.Clock.systemUTC(),verifier).baseline();
        var check=IsolatedPricingVerifier.command(supervisor(asep48,asep48?"--asep48-check":"--execution-check"),Duration.ofSeconds(10),1024);
        if(check.exitCode()!=0)throw unavailable();
        System.out.println("READY: protected Java identity, dummy LoadCredential, existing baseline and isolated prompt; no Jira read, model generation, reservation or evidence issued");
    }
    static void live(Path runtime)throws Exception{live(runtime,false);}
    static void live(Path runtime,boolean asep48) throws Exception {
        Path install=Path.of("/opt/asep/vn-t16-recovery");
        var config=authenticate(asep48);
        long uid=config.serviceUid();
        var verifier=new IsolatedPricingVerifier(install.resolve("node"),config.nodeManifestSha256(),install.resolve("pricing-oracle.mjs"));
        var controller=new VnT16PricingController(install.resolve("base"),evidence(asep48),uid,java.time.Clock.systemUTC(),verifier);
        controller.baseline(); // Intended defect must be observed before any Jira read.
        var preflight=IsolatedPricingVerifier.command(supervisor(asep48,asep48?"--asep48-check":"--execution-check"),Duration.ofSeconds(10),1024);
        if(preflight.exitCode()!=0)throw unavailable(); // Metadata/prompt checks only; never generate before Go reserves.
        VnT16ExecutionInput.Input input=asep48?work->VnT16ExecutionInput.liveAsep48(runtime,work):work->VnT16ExecutionInput.live(runtime,work);
        run(input,request->VnT16ExecutionInput.exchange(asep48?Asep48Scope.SOCKET:Path.of("/run/asep-vn-t16-execution.sock"),request),
            (stage,payload,remaining)->{
                var result=IsolatedPricingVerifier.command(supervisor(asep48,asep48?"--asep48-stage":"--stage",stage),remaining,8192);
                if(result.exitCode()!=0)throw unavailable();return VnT16ExecutionInput.parse(result.output());
            },(run,attempt,task,version,fingerprint,expression,usage)->{
                var evidence=asep48?controller.sealAndVerify(run,attempt,task,version,fingerprint,expression,Asep48Scope.POLICY)
                    :controller.sealAndVerify(run,attempt,task,version,fingerprint,expression);
                controller.recordUsage(run,usage);return evidence;
            });
    }
    private static io.github.qhung13.asep.codedelivery.VnT16RecoveryRuntime.Settings authenticate(boolean asep48){
        return asep48?io.github.qhung13.asep.codedelivery.VnT16RecoveryRuntime.authenticateAsep48():io.github.qhung13.asep.codedelivery.VnT16RecoveryRuntime.authenticate();
    }
    private static Path evidence(boolean asep48){
        return asep48?Asep48Scope.STATE.resolve("candidate"):Path.of("/var/lib/asep-vn-t16-recovery/evidence");
    }
    private static java.util.List<String> supervisor(boolean asep48,String... args){
        var install=asep48?Asep48Scope.INSTALL:Path.of("/opt/asep/vn-t16-recovery");
        var command=new java.util.ArrayList<>(java.util.List.of("/usr/bin/python3","-I","-B",install.resolve("vn_t16_investigate.py").toString()));
        command.addAll(java.util.List.of(args));return command;
    }
    static void run(VnT16ExecutionInput.Input input,Authority authority,Model model,Candidate controller)throws Exception{
        var before=authority.call(Map.of("action","status"));
        if(!before.path("state").asString().equals("READY"))throw unavailable();
        input.collect(snapshot->{
            JsonNode admitted;
            try{admitted=authority.call(Map.of("action","admit","fingerprint",snapshot.fingerprint()));}
            catch(IOException uncertain){admitted=authority.call(Map.of("action","status"));}
            String run=admitted.path("runId").asString();
            if(!admitted.path("state").asString().equals("ADMITTED")||admitted.path("version").asLong()!=0||!validUuid(run)||!snapshot.fingerprint().equals(admitted.path("fingerprint").asString()))throw unavailable();
            execute(snapshot.payload(),authority,model,controller,run,snapshot.fingerprint());
        });
    }
    private static boolean validUuid(String value){return value.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");}
    private static void execute(Path payload,Authority authority,Model model,Candidate controller,String run,String fingerprint)throws Exception{
        long version=0;String evidenceId=null;JsonNode permit=null;Map<String,Object> advance=null;
        var usage=new java.util.ArrayList<VnT16PricingController.Usage>();
        String phase="start";
        try{
            for(String stage:java.util.List.of("INVESTIGATING","PLANNING","IMPLEMENTING","VERIFYING")){
                phase=stage+" reserve";
                // A lost permit never results in another model call or reserve.
                permit=authority.call(Map.of("action","reserve","runId",run,"fingerprint",fingerprint,"version",version));
                phase=stage+" permit validation";
                var lease=permit.path("lease");long current=permit.path("version").asLong();
                if(!lease.path("RunID").asString().equals(run)||!lease.path("Stage").asString().equals(stage)||!lease.path("ClaimantID").asString().equals("protected-candidate-controller")||lease.path("LeaseEpoch").asLong()!=1||!fingerprint.equals(permit.path("fingerprint").asString()))throw unavailable();
                String task=lease.path("TaskID").asString(),attempt=lease.path("AttemptID").asString();
                if(!validUuid(task)||!validUuid(attempt))throw unavailable();
                Instant runDeadline=Instant.parse(permit.path("runDeadline").asString()),modelDeadline=Instant.parse(permit.path("modelDeadline").asString());
                Duration remaining=Duration.between(Instant.now(),modelDeadline);
                if(remaining.isNegative()||remaining.isZero()||modelDeadline.isAfter(runDeadline))throw unavailable();
                advance=new LinkedHashMap<>();
                advance.put("OperationID",UUID.nameUUIDFromBytes(("vn-t16:result:"+run+":"+stage).getBytes(java.nio.charset.StandardCharsets.US_ASCII)).toString());
                advance.put("Lease",JSON.convertValue(lease,Map.class));advance.put("ExpectedRunVersion",current);advance.put("PolicyEpoch",1);advance.put("SourceFingerprint",fingerprint);
                advance.put("EvidenceRef","vn-t16:stage-failed");
                if(!stage.equals("VERIFYING")){
                    if(permit.path("tokenLimit").asInt()!=1024)throw unavailable();
                    phase=stage+" model";
                    Instant called=Instant.now();var response=model.call(switch(stage){case "INVESTIGATING"->"investigation";case "IMPLEMENTING"->"implementation";default->"planning";},payload,remaining);
                    int tokens=response.path("outputTokens").asInt();
                    if(tokens<1||tokens>1024||!response.path("modelDigest").asString().equals("8aeec6117f014a5738039c6a9af180cb259f4b495ed71dce3455699cf106dde4")||!response.path("runtimeVersion").asString().equals("0.40.8")||!response.path("model").asString().equals("asep-qwen35-9b-8k:latest")||!Instant.now().isBefore(modelDeadline))throw unavailable();
                    var proposal=response.path("proposal");validateProposal(stage,proposal);
                    byte[] bytes=JSON.writeValueAsBytes(proposal);
                    usage.add(new VnT16PricingController.Usage(stage,tokens,Duration.between(called,Instant.now()).toMillis(),sha(bytes)));
                    if(stage.equals("IMPLEMENTING")){
                        phase=stage+" seal and independent tests";
                        var evidence=controller.seal(UUID.fromString(run),UUID.fromString(attempt),UUID.fromString(task),current,fingerprint,proposal.path("expression").asString(),java.util.List.copyOf(usage));
                        evidenceId=evidence.evidenceId().toString();
                        phase=stage+" register evidence";
                        var confirmed=authority.call(Map.of("action","evidence","evidence",evidence));
                        if(!evidenceId.equals(confirmed.path("evidenceId").asString()))throw unavailable();
                        advance.put("SealedCandidateEvidenceID",evidenceId);
                    }else{
                        Path prior=payload.resolve("workspace/prior.json");
                        Files.write(prior,bytes,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS);
                    }
                    advance.put("EvidenceRef","vn-t16:proposal:"+sha(bytes));
                }else{
                    if(permit.path("tokenLimit").asInt()!=0||evidenceId==null)throw unavailable();
                    advance.put("EvidenceRef","vn-t16:candidate:"+evidenceId);
                }
                phase=stage+" commit handoff";
                var result=authority.call(Map.of("action","advance","advance",advance));
                version=result.path("RunVersion").asLong();
                if(version!=current+1)throw unavailable();
                advance=null;
            }
            var finalStatus=authority.call(Map.of("action","status"));
            if(!finalStatus.path("state").asString().equals("REVIEWING")||finalStatus.path("version").asLong()!=5)throw unavailable();
            // Usage contains no ticket, prompt or model-generated text.
            Files.write(payload.resolve("workspace/usage.json"),JSON.writeValueAsBytes(usage),StandardOpenOption.CREATE_NEW);
        }catch(Exception failure){
            if(advance!=null){
                // First reconcile status. If a result committed, never turn a
                // successful later stage into a failure or dispatch another call.
                var status=authority.call(Map.of("action","status"));
                if(status.path("version").asLong()==((Number)advance.get("ExpectedRunVersion")).longValue()){
                    advance.put("OperationID",UUID.nameUUIDFromBytes(("vn-t16:stop:"+run+":"+permit.path("lease").path("Stage").asString()).getBytes(java.nio.charset.StandardCharsets.US_ASCII)).toString());
                    advance.put("EvidenceRef","vn-t16:execution-failed");advance.remove("SealedCandidateEvidenceID");
                    authority.call(Map.of("action","stop","advance",advance));
                }
            }
            throw new IOException("VN-T16 execution stopped at "+phase+" ("+failure.getClass().getSimpleName()+")");
        }
    }
    private static void validateProposal(String stage,JsonNode proposal)throws IOException{
        Set<String> expected=switch(stage){case "INVESTIGATING"->Set.of("finding","test_case");case "PLANNING"->Set.of("path","change","test");default->Set.of("expression");};
        if(!proposal.isObject()||proposal.size()!=expected.size())throw unavailable();
        for(String key:expected)if(!proposal.path(key).isString()||proposal.path(key).asString().isBlank()||proposal.path(key).asString().length()>2048)throw unavailable();
        if(stage.equals("PLANNING")&&!proposal.path("path").asString().equals("src/pricing.js"))throw unavailable();
    }
    private static String sha(byte[] bytes)throws Exception{return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));}
    private static IOException unavailable(){return new IOException("VN-T16 local execution unavailable; reconcile before any retry");}
}
