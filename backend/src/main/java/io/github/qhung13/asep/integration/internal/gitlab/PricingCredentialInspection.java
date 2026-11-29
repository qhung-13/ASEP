package io.github.qhung13.asep.integration.internal.gitlab;

import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import io.github.qhung13.asep.integration.Asep48Scope;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Exact VN-T16 token metadata check. Eight GETs maximum; no raw captures,
 * settings mutations, old token usage, enrollment PASS or credential recovery. */
public final class PricingCredentialInspection {
 private static final JsonMapper JSON=JsonMapper.builder().enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
 private PricingCredentialInspection(){}
 private static final LocalDate TOKEN_EXPIRY = LocalDate.of(2000, 1, 27);
 private static final Path ROOT = Path.of("/var/lib/asep/executor/private");
 public static void run(){
  withSuppressedLogging(() -> publishReports(ROOT,"20000126",TOKEN_EXPIRY,"vn-t16-"));
 }
 public static void runSuccessor(Instant windowStart,Instant windowEnd,boolean fresh){
  var day=successorCredentialDay(windowStart);
  var expiry=day.plusDays(1);
  require(!expiry.atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(windowEnd),"credential would expire during the reviewed window");
  var prefix=fresh?"vn-t16-successor-fresh-":"vn-t16-successor-";
  withSuppressedLogging(() -> publishReports(ROOT,day.format(DateTimeFormatter.BASIC_ISO_DATE),expiry,prefix));
 }
 public static void runAsep48(Instant windowStart,Instant windowEnd){
  var day=successorCredentialDay(windowStart);
  var expiry=day.plusDays(1);
  require(expiry.atStartOfDay(ZoneOffset.UTC).toInstant().isAfter(windowEnd),"credential would expire during the FIXTURE-48 window");
  withSuppressedLogging(() -> {
   var reports=new LinkedHashMap<String,Object>();
   try(var transport=new GitLabReadHttpClientFactory()){
    for(boolean writer:new boolean[]{false,true}){
     String kind=writer?"write":"read";
     Path file=Asep48Scope.STATE.resolve("credentials/gitlab-"+kind+".credential");
     var report=OwnerSuppliedCredentialFile.withReadClient(file,transport,client->
          inspect(client,writer,Clock.systemUTC(),day.format(DateTimeFormatter.BASIC_ISO_DATE),expiry,"asep-mvp48-"));
     reports.put(kind,report);
    }
    if(Objects.equals(((Map<?,?>)reports.get("read")).get("tokenId"),((Map<?,?>)reports.get("write")).get("tokenId")))throw denied();
    System.out.println(JSON.writeValueAsString(reports));
   }catch(Exception failure){throw denied();}
  });
 }

 static LocalDate successorCredentialDay(Instant windowStart){
  return windowStart.atOffset(ZoneOffset.UTC).toLocalDate();
 }

 private static void withSuppressedLogging(Runnable action) {
  // This is an isolated explicit command, not application logging configuration.
  var context=(ch.qos.logback.classic.LoggerContext)org.slf4j.LoggerFactory.getILoggerFactory();
  var filter=new ch.qos.logback.classic.turbo.TurboFilter(){public ch.qos.logback.core.spi.FilterReply decide(org.slf4j.Marker m,ch.qos.logback.classic.Logger l,ch.qos.logback.classic.Level v,String f,Object[] a,Throwable t){return ch.qos.logback.core.spi.FilterReply.DENY;}};
  filter.start();context.getTurboFilterList().add(0,filter);
  try { action.run(); } finally { context.getTurboFilterList().remove(filter);filter.stop(); }
 }

 private static void publishReports(Path root,String nameSuffix,LocalDate expiry,String reportPrefix) {
  try(var transport=new GitLabReadHttpClientFactory()){
   for(boolean writer:new boolean[]{false,true}){
    String kind=writer?"write":"read";Path output=root.resolve(reportPrefix+kind+"-credential-check.json");
    if(Files.exists(output,LinkOption.NOFOLLOW_LINKS))throw denied();
    var report=OwnerSuppliedCredentialFile.withReadClient(root.resolve("gitlab-"+kind+".credential"),transport,
        client->inspect(client,writer,Clock.systemUTC(),nameSuffix,expiry));
    byte[] bytes=JSON.writeValueAsBytes(report);
    try(var file=java.nio.channels.FileChannel.open(output,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))){var buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining())file.write(buffer);file.force(true);}
    System.out.println("VERIFIED: "+kind+" GET-only token identity/name/scopes/expiry, Developer30, project/base and protected-main push denial; not enrollment");
   }
  }catch(Exception failure){throw denied();}
 }

 /** A one-credential GET-only diagnostic. Existing reports and tokens stay intact.
  * The Owner runs this from the reviewed diagnostic JAR under the executor UID. */
 public static void main(String[] args) {
  try {
   if (args.length != 1 || !Set.of("read", "write", "read-access", "guest-token-ids").contains(args[0])
           || Files.readAllLines(Path.of("/proc/self/status")).stream().noneMatch(
                  line -> line.matches("Uid:\\s+991\\s+991\\s+991\\s+991\\s*"))) throw denied();
   withSuppressedLogging(() -> {
    if (args[0].equals("guest-token-ids")) printGuestTokenIds();
    else diagnose(args[0]);
   });
  } catch (Exception unavailable) {
   System.out.println("STOP: credential diagnostic setup or protected credential read failed");
   System.exit(1);
  }
 }

 private static void diagnose(String kind) {
  boolean accessOnly = kind.equals("read-access");
  String credential = accessOnly ? "read" : kind;
  try (var transport = new GitLabReadHttpClientFactory()) {
   String result = OwnerSuppliedCredentialFile.withReadClient(ROOT.resolve("gitlab-"+credential+".credential"),
       transport, client -> {
    try {
     if (accessOnly) return inspectProjectAccess(client).description();
     inspect(client, kind.equals("write"), Clock.systemUTC());
     return "PASS: all four GET checks and token/project/protected-main metadata matched";
    } catch (InspectionFailure failure) {
     return "FAIL: "+failure.getMessage();
    }
   });
   System.out.println("DIAGNOSTIC "+credential+" "+result);
  } catch (Exception unavailable) {
   System.out.println("DIAGNOSTIC "+credential+" FAIL: protected file or HTTPS client setup rejected");
  }
 }
 private static void printGuestTokenIds() {
  var ids = new ArrayList<Long>();
  try (var transport = new GitLabReadHttpClientFactory()) {
   for (String kind : List.of("read", "write")) {
    var lookup = OwnerSuppliedCredentialFile.withReadClient(ROOT.resolve("gitlab-"+kind+".credential"),
        transport, client -> {
     try { return Map.entry(lookupGuestTokenId(client,kind.equals("write"),Clock.systemUTC()), ""); }
     catch (InspectionFailure failure) { return Map.entry(0L,failure.getMessage()); }
    });
    if (lookup.getKey() == 0) {
     System.out.println("DIAGNOSTIC "+kind+" FAIL: "+lookup.getValue());
     return;
    }
    ids.add(lookup.getKey());
   }
   require(!ids.get(0).equals(ids.get(1)),"Guest token IDs are not distinct");
   System.out.println("GUEST_TOKEN_IDS reader="+ids.get(0)+" writer="+ids.get(1));
  } catch (Exception unavailable) {
   System.out.println("STOP: Guest token lookup unavailable; private output suppressed");
  }
 }

 static long lookupGuestTokenId(RestClient client, boolean writer, Clock clock) {
  var token = get(client,"/personal_access_tokens/self");
  String name = "asep-vn-t16-"+(writer?"writer":"reader")+"-20000126";
  require(name.equals(token.path("name").asString()),"token name mismatch");
  require(token.path("active").isBoolean()&&token.path("active").asBoolean()
      &&token.path("revoked").isBoolean()&&!token.path("revoked").asBoolean(),"token is not active and unrevoked");
  require(token.path("expires_at").asString("").equals(TOKEN_EXPIRY.toString())
      && TOKEN_EXPIRY.atStartOfDay(ZoneOffset.UTC).toInstant().isAfter(clock.instant()),"token expiry does not match");
  var scopes = new HashSet<String>();
  require(token.path("scopes").isArray(),"token scope response shape");
  for (var item : token.path("scopes")) {
   require(item.isString()&&scopes.add(item.asString()),"token scope response shape");
  }
  require(scopes.equals(writer?Set.of("api","write_repository"):Set.of("read_api","read_repository")),"token scopes mismatch");
  require(inspectProjectAccess(client).effective()==10,"token does not have effective Guest access in project 87786140");
  return number(token,"id");
 }

 static Map<String,Object> inspect(RestClient client,boolean writer,Clock clock){
  return inspect(client,writer,clock,"20000126",TOKEN_EXPIRY);
 }
 static Map<String,Object> inspect(RestClient client,boolean writer,Clock clock,String nameSuffix,LocalDate expectedDate){
  return inspect(client,writer,clock,nameSuffix,expectedDate,"asep-vn-t16-");
 }
 static Map<String,Object> inspect(RestClient client,boolean writer,Clock clock,String nameSuffix,LocalDate expectedDate,String prefix){
  Instant start=clock.instant();
  try{
   JsonNode user=get(client,"/user"),token=get(client,"/personal_access_tokens/self"),project=get(client,"/projects/87786140"),main=get(client,"/projects/87786140/repository/branches/main");
   require(token.path("scopes").isArray(),"token scope response shape");
   var scopes=new HashSet<String>();for(var item:token.path("scopes")){require(item.isString()&&scopes.add(item.asString()),"token scope response shape");}
   var expected=writer?Set.of("api","write_repository"):Set.of("read_api","read_repository");
   require(token.path("expires_at").asString("").equals(expectedDate.toString()),"token expiry date does not match the approved date");
   Instant expiry=expectedDate.atStartOfDay(ZoneOffset.UTC).toInstant();
   ProjectAccess access=projectAccess(project);
   String name=prefix+(writer?"writer":"reader")+"-"+nameSuffix;
   require(user.path("bot").isBoolean()&&user.path("bot").asBoolean(),"authenticated user is not a bot");
   long userId=number(user,"id"), tokenId=number(token,"id");
   require(number(token,"user_id")==userId,"token bot identity mismatch");
   require(token.path("active").isBoolean()&&token.path("active").asBoolean()
       &&token.path("revoked").isBoolean()&&!token.path("revoked").asBoolean(),"token inactive, revoked, or status absent");
   require(name.equals(token.path("name").asString()),"token name mismatch");
   require(scopes.equals(expected),"token scopes mismatch");
   require(expiry.isAfter(clock.instant()),"token expired");
   require(number(project,"id")==87786140&&"qhung-13/asep-m01-sandbox".equals(project.path("path_with_namespace").asString()),"project identity mismatch");
   require("main".equals(project.path("default_branch").asString())&&project.path("archived").isBoolean()&&!project.path("archived").asBoolean(),"project default branch or archive status mismatch");
   require(access.effective()==30,"effective project access differs from Developer. "+access.description());
   require("main".equals(main.path("name").asString())&&main.path("protected").isBoolean()&&main.path("protected").asBoolean(),"main branch protection missing");
   require(main.path("can_push").isBoolean()&&!main.path("can_push").asBoolean(),"protected-main direct-push denial absent");
   require("438105394664f7332eb920a172c429f9428bb867".equals(main.path("commit").path("id").asString()),"main head differs from the pinned base");
   return Map.of("schema","asep.vn-t16.credential-check.v1","tokenId",tokenId,"botId",userId,"name",name,"scopes",expected,"expiresAt",expiry,"inspectionStartedAt",start,"inspectionCompletedAt",clock.instant(),"projectId",87786140,"liveGate","BLOCKED until independent exact-candidate enrollment and approval");
  }catch(InspectionFailure failure){throw failure;}
  catch(Exception rejected){throw new InspectionFailure("unexpected response metadata shape");}
 }
 static ProjectAccess inspectProjectAccess(RestClient client) {
  var project=get(client,"/projects/87786140");
  require(number(project,"id")==87786140
      &&"qhung-13/asep-m01-sandbox".equals(project.path("path_with_namespace").asString()),"project identity mismatch");
  return projectAccess(project);
 }

 private static ProjectAccess projectAccess(JsonNode project) {
  var permissions=project.path("permissions");
  return new ProjectAccess(access(permissions.path("project_access")),access(permissions.path("group_access")));
 }

 record ProjectAccess(Integer project, Integer group) {
  int effective() { return Math.max(project == null ? -1 : project, group == null ? -1 : group); }
  String description() {
   return "project_access="+value(project)+" group_access="+value(group)
       +" effective="+(project==null&&group==null?"absent":Integer.toString(effective()))+" expected=30";
  }
  private static String value(Integer level) { return level==null?"absent":Integer.toString(level); }
 }

 private static Integer access(JsonNode node){
  if(node.isMissingNode()||node.isNull())return null;
  var level=node.path("access_level");
  require(node.isObject()&&level.isIntegralNumber()&&level.canConvertToInt(),"project permission response shape");
  return level.asInt();
 }
 private static long number(JsonNode n,String field){var value=n.path(field);if(!value.isIntegralNumber()||!value.canConvertToLong()||value.asLong()<1)throw denied();return value.asLong();}
 private static JsonNode get(RestClient c,String path){
  try {
   return c.get().uri(path).exchange((request,response)->{
    require(response.getStatusCode().value()==200,"GET "+path+" returned HTTP "+response.getStatusCode().value());
    require(response.getHeaders().getContentType()!=null
        &&org.springframework.http.MediaType.APPLICATION_JSON.isCompatibleWith(response.getHeaders().getContentType()),"GET "+path+" response is not JSON");
    byte[] body=response.getBody().readNBytes(65537);
    try {
     require(body.length>0&&body.length<=65536,"GET "+path+" response length invalid");
     var node=JSON.readTree(body);
     require(node.isObject(),"GET "+path+" response is not an object");
     return node;
    } finally { Arrays.fill(body,(byte)0); }
   });
  } catch (InspectionFailure failure) { throw failure; }
  catch (Exception rejected) { throw new InspectionFailure("GET "+path+" transport or JSON decoding failed"); }
 }

 private static void require(boolean accepted,String reason) {
  if (!accepted) throw new InspectionFailure(reason);
 }
 private static final class InspectionFailure extends IllegalStateException {
  InspectionFailure(String reason) { super(reason); }
 }

 private static IllegalStateException denied(){return new IllegalStateException("VN-T16 credential inspection unavailable/mismatched; no mutation attempted");}
}
