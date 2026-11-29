package io.github.qhung13.asep.codedelivery;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryPreparation.*;

/** Candidate-only VN-T16 profile. No VN-T14 request, Owner grant, or delivery
 * capability is produced. The same trusted seal/verification record types and
 * Go authority evidence store are used. All proposal bytes remain untrusted. */
public final class VnT16PricingController {
    public static final String BASE = "438105394664f7332eb920a172c429f9428bb867";
    public static final String BASE_TREE = "46f518a13bb170793ff1d9d57b94b9075fd198c7";
    public static final String BASE_BLOB = "105f7427376bdc4bcd08410790db8d862e8bc700";
    public static final String ORACLE = "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12";
    public static final String IMAGE = "fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293";
    public static final String PROFILE = DeliveryIntent.hash(List.of("asep.vn-t16.pricing-verification.v1", BASE, BASE_TREE, BASE_BLOB, ORACLE, IMAGE, "src/pricing.js", "8", "300"));
    public record Candidate(String schema, UUID runId, UUID attemptId, long runVersion, String policyId,
            long policyEpoch, String sourceFingerprint, String baseSha, String commitSha, String treeSha,
            String manifestSha256, String path) {}
    public record Evidence(UUID evidenceId, UUID taskId, long leaseEpoch, Candidate candidate, Seal seal, Verification verification) {}
    public record Result(int exitCode, byte[] output) {}
    public record Usage(String stage,int outputTokens,long elapsedMillis,String proposalSha256) {}
    public void recordUsage(UUID run,List<Usage> usage)throws Exception{
        if(usage.size()!=3)throw denied();
        int tokens=0;for(var u:usage){if(u.outputTokens()<1||u.outputTokens()>1024||u.elapsedMillis()<0||!u.proposalSha256().matches("[0-9a-f]{64}"))throw denied();tokens+=u.outputTokens();}
        if(tokens>3072)throw denied();
        ProtectedCandidateController.write(evidenceRoot.resolve(run.toString()).resolve("usage.json"),JdbcDeliveryLedger.JSON.writeValueAsBytes(Map.of("schema","asep.vn-t16.usage.v1","runId",run,"modelDigest","8aeec6117f014a5738039c6a9af180cb259f4b495ed71dce3455699cf106dde4","runtimeVersion","0.40.8","stages",usage)));
    }
    @FunctionalInterface public interface Oracle { Result verify(Path frozenSource) throws Exception; }
    public static final String MVP_POLICY = io.github.qhung13.asep.integration.Asep48Scope.POLICY;
    private static final String HISTORICAL_POLICY = "vn-t16-local-v1";

    private final Path baseObjects, evidenceRoot;
    private final long uid, baseUid;
    private final Clock clock;
    private final Oracle oracle;
    public VnT16PricingController(Path baseObjects, Path evidenceRoot, long uid, Clock clock, Oracle oracle) {
        this(baseObjects,evidenceRoot,uid,clock,oracle,0);
    }
    VnT16PricingController(Path baseObjects,Path evidenceRoot,long uid,Clock clock,Oracle oracle,long baseUid){
        this.baseObjects=baseObjects;this.evidenceRoot=evidenceRoot;this.uid=uid;this.clock=clock;this.oracle=oracle;this.baseUid=baseUid;
    }
    public void baseline() throws Exception {
        Path baseline=baseObjects.resolve("pricing.js");
        byte[] source=ProtectedOperatorFiles.read(baseObjects,baseline,baseUid,4096,false);
        if (!gitId(ObjectType.BLOB,source).equals(BASE_BLOB)) throw denied();
        var report=parse(oracle.verify(baseline));
        var failed=new java.util.HashSet<String>();
        for(var test:report.path("results")) if(!test.path("passed").asBoolean()) failed.add(test.path("name").asString());
        if(report.path("failed").asInt()!=3 || !failed.equals(java.util.Set.of("percentage","fractional percentage","full discount"))) throw denied();
    }
    /** The trusted Java supervisor calls this only after waitFor has reaped the
     * isolated proposal process. No agent-supplied stopped-at flag is accepted. */
    public Evidence sealAndVerify(UUID run,UUID attempt,UUID task,long version,String fingerprint,String expression) throws Exception {
        return sealAndVerify(run,attempt,task,version,fingerprint,expression,HISTORICAL_POLICY);
    }
    public Evidence sealAndVerify(UUID run,UUID attempt,UUID task,long version,String fingerprint,String expression,String policy) throws Exception {
        if (!HISTORICAL_POLICY.equals(policy) && !MVP_POLICY.equals(policy)) throw denied();
        if(version!=3 || fingerprint==null || !fingerprint.matches("[0-9a-f]{64}")) throw denied();
        ProtectedOperatorFiles.directory(evidenceRoot,uid,true);
        Path batch=Files.createDirectory(evidenceRoot.resolve(run.toString()),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        byte[] base=read("base.commit",ObjectType.COMMIT,BASE,8192);
        byte[] root=read("base.tree",ObjectType.TREE,BASE_TREE,1048576);
        if(!commit(base).tree().equals(BASE_TREE))throw denied();
        var rootEntries=new ArrayList<>(tree(root));
        var src=rootEntries.stream().filter(e->e.name().equals("src")&&e.mode().equals("40000")).findFirst().orElseThrow(VnT16PricingController::denied);
        byte[] srcTree=read("src.tree",ObjectType.TREE,src.sha(),1048576);
        var srcEntries=new ArrayList<>(tree(srcTree));
        var pricing=srcEntries.stream().filter(e->e.name().equals("pricing.js")&&e.mode().equals("100644")&&e.sha().equals(BASE_BLOB)).findFirst().orElseThrow(VnT16PricingController::denied);
        byte[] source=replace(read("pricing.js",ObjectType.BLOB,BASE_BLOB,4096),expression);
        String blob=gitId(ObjectType.BLOB,source);
        srcEntries.set(srcEntries.indexOf(pricing),new Entry("100644","pricing.js",blob));
        byte[] changedSrc=encode(srcEntries);String srcSha=gitId(ObjectType.TREE,changedSrc);
        rootEntries.set(rootEntries.indexOf(src),new Entry("40000","src",srcSha));
        byte[] changedRoot=encode(rootEntries);String treeSha=gitId(ObjectType.TREE,changedRoot);
        long seconds=clock.instant().getEpochSecond();
        byte[] candidate=("tree "+treeSha+"\nparent "+BASE+"\nauthor ASEP Controller <controller@invalid> "+seconds+" +0000\ncommitter ASEP Controller <controller@invalid> "+seconds+" +0000\n\nVN-T16 local pricing verification "+run+"\n").getBytes(StandardCharsets.US_ASCII);
        String sha=gitId(ObjectType.COMMIT,candidate);
        String manifest=DeliveryIntent.hash(List.of("asep.vn-t16.pricing-manifest.v1",run.toString(),attempt.toString(),fingerprint,BASE,sha,treeSha,"src/pricing.js","100644",blob,ControllerEvidenceStore.digest(source),ORACLE,IMAGE));
        var identity=new Candidate("asep.vn-t16.candidate.v1",run,attempt,version,policy,1,fingerprint,BASE,sha,treeSha,manifest,"src/pricing.js");
        Path objects=Files.createDirectory(batch.resolve("objects"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---")));
        for(var object:Map.of("base.commit",base,"candidate.commit",candidate,"base.tree",root,"src.tree",srcTree,"candidate.tree",changedRoot,"candidate-src.tree",changedSrc,"pricing.js",source).entrySet())
            ProtectedCandidateController.write(objects.resolve(object.getKey()),object.getValue());
        // Every writer descriptor is closed before sealing; the test child sees
        // only these immutable source bytes and the independently pinned oracle.
        Instant stopped=clock.instant(),sealed=clock.instant();UUID sealId=UUID.randomUUID();
        var seal=new Seal(sealId,run,attempt,BASE,sha,treeSha,manifest,stopped,sealed,sealed.plusSeconds(300));
        Files.setPosixFilePermissions(objects.resolve("pricing.js"),PosixFilePermissions.fromString("r--r--r--"));
        var result=oracle.verify(objects.resolve("pricing.js"));var report=parse(result);
        if(report.path("failed").asInt()!=0 || result.exitCode()!=0 || !java.util.Arrays.equals(source,Files.readAllBytes(objects.resolve("pricing.js"))))throw denied();
        Instant verified=clock.instant();
        var verification=new Verification(UUID.randomUUID(),run,attempt,sealId,manifest,PROFILE,ORACLE,IMAGE,ControllerEvidenceStore.digest(result.output()),8,8,0,0,0,false,verified,verified.plusSeconds(300));
        var evidence=new Evidence(UUID.randomUUID(),task,1,identity,seal,verification);
        ProtectedCandidateController.write(batch.resolve("evidence.json"),JdbcDeliveryLedger.JSON.writeValueAsBytes(evidence));
        try(var channel=java.nio.channels.FileChannel.open(batch,java.nio.file.StandardOpenOption.READ)){channel.force(true);}
        return evidence;
    }
    private byte[] read(String name,ObjectType type,String sha,int maximum) {
        byte[] b=ProtectedOperatorFiles.read(baseObjects,baseObjects.resolve(name),baseUid,maximum,false);
        if(!gitId(type,b).equals(sha))throw denied();return b;
    }
    static byte[] replace(byte[] base,String expression) {
        if(expression==null||!expression.matches("[a-zA-Z0-9 */().+\\-]{1,120}")||expression.contains("/*")||expression.contains("//")||expression.contains("++")||expression.contains("--"))throw denied();
        var names=new java.util.HashSet<String>();var matcher=java.util.regex.Pattern.compile("[a-zA-Z]+").matcher(expression);while(matcher.find())names.add(matcher.group());
        if(!names.equals(java.util.Set.of("price","discountPercent")))throw denied();
        String source=new String(base,StandardCharsets.UTF_8),anchor="  return price - price * discountPercent;\n";
        if(source.indexOf(anchor)<0||source.indexOf(anchor)!=source.lastIndexOf(anchor))throw denied();
        byte[] result=source.replace(anchor,"  return "+expression+";\n").getBytes(StandardCharsets.UTF_8);
        if(java.util.Arrays.equals(base,result))throw denied();return result;
    }
    private static byte[] encode(List<Entry> entries) {
        var out=new ByteArrayOutputStream();for(var e:entries){out.writeBytes((e.mode()+" "+e.name()+"\0").getBytes(StandardCharsets.US_ASCII));out.writeBytes(java.util.HexFormat.of().parseHex(e.sha()));}return out.toByteArray();
    }
    static tools.jackson.databind.JsonNode parse(Result result) {
        if(result.output().length>4096)throw denied();
        var report=JdbcDeliveryLedger.JSON.readTree(result.output());
        if(!report.path("profile").asString().equals("vn-t16-pricing-oracle-v1")||report.path("discovered").asInt()!=8||report.path("executed").asInt()!=8||report.path("skipped").asInt()!=0||!report.path("results").isArray()||report.path("results").size()!=8)throw denied();
        int failures=0;var names=new java.util.HashSet<String>();for(var test:report.path("results")){
            if(!test.path("passed").isBoolean()||!names.add(test.path("name").asString()))throw denied();if(!test.path("passed").asBoolean())failures++;
        }
        if(report.path("failed").asInt()!=failures||result.exitCode()!=(failures==0?0:1))throw denied();return report;
    }
    private static IllegalStateException denied(){return new IllegalStateException("VN-T16 protected pricing evidence unavailable");}
}
