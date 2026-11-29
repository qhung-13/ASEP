package io.github.qhung13.asep.integration.internal.gitlab;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.http.MediaType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.junit.jupiter.api.Assertions.*;

class PricingCredentialInspectionTest {
 Map<String,Object> inspect(boolean writer,String fault){
  return inspect(writer,fault,false);
 }
 Map<String,Object> inspect(boolean writer,String fault,boolean successor){
  var builder=RestClient.builder().baseUrl("https://fixture.invalid/api/v4");var mock=MockRestServiceServer.bindTo(builder).build();
  String user="{\"id\":7,\"bot\":true}",token="{\"id\":8,\"user_id\":7,\"active\":true,\"revoked\":false,\"name\":\"asep-vn-t16-"+(writer?"writer":"reader")+"-20000126\",\"scopes\":"+(writer?"[\"api\",\"write_repository\"]":"[\"read_api\",\"read_repository\"]")+",\"expires_at\":\"2000-01-27\"}";
  String project="{\"id\":87786140,\"path_with_namespace\":\"qhung-13/asep-m01-sandbox\",\"default_branch\":\"main\",\"archived\":false,\"permissions\":{\"project_access\":{\"access_level\":30}}}",main="{\"name\":\"main\",\"protected\":true,\"can_push\":false,\"commit\":{\"id\":\"438105394664f7332eb920a172c429f9428bb867\"}}";
  switch(fault){case "scope-object"->token=token.replace("[\"api\",\"write_repository\"]","{\"one\":\"api\",\"two\":\"write_repository\"}").replace("[\"read_api\",\"read_repository\"]","{\"one\":\"read_api\",\"two\":\"read_repository\"}");case "string-access"->project=project.replace("\"access_level\":30","\"access_level\":\"30\"");case "string-id"->token=token.replace("\"id\":8","\"id\":\"8\"");case "duplicate-json"->token=token.replace("\"id\":8","\"id\":8,\"id\":8");case "trailing-json"->token=token+"{}";case "overlong"->token=token.replace("2000-01-27","2000-01-28");case "old-name"->token=token.replace("-20000126","-20000125");case "expired"->token=token.replace("2000-01-27","2000-01-04");case "scope"->token=token.replace("write_repository","read_repository").replace("read_api","api");case "identity"->token=token.replace("\"user_id\":7","\"user_id\":9");case "wrong-project"->project=project.replace("87786140","42");case "elevated"->project=project.replace(":30",":40");case "main-push"->main=main.replace("\"can_push\":false","\"can_push\":true");case "unprotected"->main=main.replace("\"protected\":true","\"protected\":false");default->{}}
  if(successor&&fault.isEmpty())token=token.replace("-20000126","-20000127").replace("2000-01-27","2000-01-28");
  String[] paths={"/user","/personal_access_tokens/self","/projects/87786140","/projects/87786140/repository/branches/main"};String[] bodies={user,token,project,main};
  for(int i=0;i<paths.length;i++)mock.expect(requestTo("https://fixture.invalid/api/v4"+paths[i])).andExpect(method(org.springframework.http.HttpMethod.GET)).andRespond(withSuccess(bodies[i],MediaType.APPLICATION_JSON));
  var report=successor?PricingCredentialInspection.inspect(builder.build(),writer,
      Clock.fixed(Instant.parse("2000-01-27T14:30:00Z"),ZoneOffset.UTC),"20000127",LocalDate.of(2000,1,28))
      :PricingCredentialInspection.inspect(builder.build(),writer,Clock.fixed(Instant.parse("2000-01-26T06:52:00Z"),ZoneOffset.UTC));mock.verify();return report;
 }
 @Test void separateScopedTokensAreGetOnlyAndNotEnrollment(){for(boolean writer:new boolean[]{false,true}){var report=inspect(writer,"");assertEquals(8L,report.get("tokenId"));assertEquals(87786140,report.get("projectId"));assertTrue(report.get("liveGate").toString().startsWith("BLOCKED"));}}
 @Test void successorPinsRequireNewNamesAndTheExactExpiry(){
  for(boolean writer:new boolean[]{false,true}){
   assertEquals(Instant.parse("2000-01-28T00:00:00Z"),inspect(writer,"",true).get("expiresAt"));
   assertThrows(IllegalStateException.class,()->inspect(writer,"overlong",true));
  }
 }
 @Test void successorCredentialsUseTheReviewedWindowsUtcDate(){
  assertEquals(LocalDate.of(2000,1,27),PricingCredentialInspection.successorCredentialDay(
      Instant.parse("2000-01-28T00:30:00+07:00")));
  assertEquals(LocalDate.of(2000,1,28),PricingCredentialInspection.successorCredentialDay(
      Instant.parse("2000-01-28T12:45:00+07:00")));
  var start=Instant.parse("2000-01-28T23:50:00Z");
  var end=Instant.parse("2000-01-29T00:30:00Z");
  var failure=assertThrows(IllegalStateException.class,()->PricingCredentialInspection.runSuccessor(start,end,false));
  assertEquals("credential would expire during the reviewed window",failure.getMessage());
 }
 @Test void diagnosticReportsOnlyFixedEndpointAndHttpStatus() {
  var builder=RestClient.builder().baseUrl("https://fixture.invalid/api/v4");
  var mock=MockRestServiceServer.bindTo(builder).build();
  mock.expect(requestTo("https://fixture.invalid/api/v4/user"))
      .andExpect(method(org.springframework.http.HttpMethod.GET))
      .andRespond(withStatus(org.springframework.http.HttpStatus.UNAUTHORIZED).body("DUMMY_SECRET"));
  var failure=assertThrows(IllegalStateException.class,()->PricingCredentialInspection.inspect(builder.build(),false,Clock.systemUTC()));
  assertEquals("GET /user returned HTTP 401",failure.getMessage());
  assertNull(failure.getCause());
  mock.verify();
 }
 @Test void projectAccessProbeReportsDirectAndInheritedLevelsFromOneGet() {
  var builder=RestClient.builder().baseUrl("https://fixture.invalid/api/v4");
  var mock=MockRestServiceServer.bindTo(builder).build();
  mock.expect(requestTo("https://fixture.invalid/api/v4/projects/87786140"))
      .andExpect(method(org.springframework.http.HttpMethod.GET))
      .andRespond(withSuccess("""
          {"id":87786140,"path_with_namespace":"qhung-13/asep-m01-sandbox","permissions":{
             "project_access":{"access_level":30},"group_access":{"access_level":40}}}
          """, MediaType.APPLICATION_JSON));
  assertEquals("project_access=30 group_access=40 effective=40 expected=30",
      PricingCredentialInspection.inspectProjectAccess(builder.build()).description());
  mock.verify();
 }
 @Test void missingPermissionEntriesAreReportedAsAbsent() {
  var builder=RestClient.builder().baseUrl("https://fixture.invalid/api/v4");
  var mock=MockRestServiceServer.bindTo(builder).build();
  mock.expect(requestTo("https://fixture.invalid/api/v4/projects/87786140"))
      .andRespond(withSuccess("""
          {"id":87786140,"path_with_namespace":"qhung-13/asep-m01-sandbox","permissions":{"project_access":null}}
          """, MediaType.APPLICATION_JSON));
  assertEquals("project_access=absent group_access=absent effective=absent expected=30",
      PricingCredentialInspection.inspectProjectAccess(builder.build()).description());
  mock.verify();
 }
 @Test void guestIdLookupUsesTokenSelfAndRejectsRevokedSameName() {
  var now=Clock.fixed(Instant.parse("2000-01-26T07:00:00Z"),ZoneOffset.UTC);
  for (boolean revoked : new boolean[]{false,true}) {
   var builder=RestClient.builder().baseUrl("https://fixture.invalid/api/v4");
   var mock=MockRestServiceServer.bindTo(builder).build();
   mock.expect(requestTo("https://fixture.invalid/api/v4/personal_access_tokens/self"))
       .andExpect(method(org.springframework.http.HttpMethod.GET))
       .andRespond(withSuccess("""
           {"id":42,"active":true,"revoked":%s,"name":"asep-vn-t16-reader-20000126",
            "expires_at":"2000-01-27","scopes":["read_api","read_repository"]}
           """.formatted(revoked),MediaType.APPLICATION_JSON));
   if (revoked) {
    assertThrows(IllegalStateException.class,
        ()->PricingCredentialInspection.lookupGuestTokenId(builder.build(),false,now));
   } else {
    mock.expect(requestTo("https://fixture.invalid/api/v4/projects/87786140"))
        .andExpect(method(org.springframework.http.HttpMethod.GET))
        .andRespond(withSuccess("""
            {"id":87786140,"path_with_namespace":"qhung-13/asep-m01-sandbox",
             "permissions":{"project_access":{"access_level":10},"group_access":null}}
            """,MediaType.APPLICATION_JSON));
    assertEquals(42L,PricingCredentialInspection.lookupGuestTokenId(builder.build(),false,now));
   }
   mock.verify();
  }
 }
 @ParameterizedTest @ValueSource(strings={"expired","overlong","old-name","scope","identity","wrong-project","elevated","main-push","unprotected","string-id","duplicate-json","trailing-json","scope-object","string-access"}) void metadataMismatchFailsClosed(String fault){for(boolean writer:new boolean[]{false,true})assertThrows(IllegalStateException.class,()->inspect(writer,fault));}
}
