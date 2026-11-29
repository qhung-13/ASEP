package io.github.qhung13.asep.codedelivery;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PricingContinuationCommandTest {
 final Instant now=Instant.parse("2000-01-01T10:00:00Z");final Clock clock=Clock.fixed(now,ZoneOffset.UTC);
 PricingContinuationCommand.Scope scope(Instant expiry,boolean enabled){
  var job=new ProtectedCandidateController.Job(UUID.randomUUID(),PricingContinuationCommand.RUN,UUID.fromString("00000000-0000-4000-8000-000000002003"),6,UUID.randomUUID(),"vn-t16-local-v1",1,VnT16PricingController.BASE,"a".repeat(64));
  return new PricingContinuationCommand.Scope("b".repeat(64),job,expiry,"2f68b57bed2dfc01e73f3e86f40ef0cb9eaa8ea2fbb97c82c075312ab9d0f592",enabled,true);
 }
 @Test void continuationPurposeIsShortAndCannotExtendPolicyOrEnableItself(){
  assertDoesNotThrow(()->PricingContinuationCommand.validate(scope(now.plusSeconds(600),true),clock,true));
  assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(scope(now.minusSeconds(1),true),clock,true));
  assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(scope(now.plusSeconds(3601),true),clock,true));
  assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(scope(now.plusSeconds(60),false),clock,true));
  assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(scope(PricingContinuationCommand.POLICY_END.plusSeconds(1),true),clock,false));
 }
 @Test void historicalRecoveryDoesNotIssueNewFreshness(){
  assertDoesNotThrow(()->PricingContinuationCommand.validate(scope(now.minusSeconds(100),false),clock,false));
  assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(scope(now.minusSeconds(100),false),clock,true));
 }
 @Test void replacementPolicyRequiresItsVersionAndKeepsShortEvidenceWindow(){
  var c=scope(now.plusSeconds(600),true);var j=c.job();
  for(long[] pair:new long[][]{{7,2},{6,2},{7,1},{8,2},{8,3},{7,3},{9,4}}){
   var next=new ProtectedCandidateController.Job(j.operationId(),j.runId(),j.producerAttemptId(),pair[0],j.grantId(),j.policyId(),pair[1],j.baseSha(),j.safeCiProfileSha256());
   var updated=new PricingContinuationCommand.Scope(c.jarSha256(),next,c.expiresAt(),c.nodeManifestSha256(),true,true);
   if(pair[0]==7&&pair[1]==2||pair[0]==8&&pair[1]==3)assertDoesNotThrow(()->PricingContinuationCommand.validate(updated,clock,true));
   else assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(updated,clock,true));
  }
 }
 @Test void wrongProducerRunAndVersionCannotUsePricingContinuation(){
  var c=scope(now.plusSeconds(60),true);var j=c.job();
  for(var bad:java.util.List.of(new ProtectedCandidateController.Job(j.operationId(),UUID.randomUUID(),j.producerAttemptId(),6,j.grantId(),j.policyId(),1,j.baseSha(),j.safeCiProfileSha256()),new ProtectedCandidateController.Job(j.operationId(),j.runId(),UUID.randomUUID(),6,j.grantId(),j.policyId(),1,j.baseSha(),j.safeCiProfileSha256()),new ProtectedCandidateController.Job(j.operationId(),j.runId(),j.producerAttemptId(),5,j.grantId(),j.policyId(),1,j.baseSha(),j.safeCiProfileSha256()))){
   assertThrows(IllegalStateException.class,()->PricingContinuationCommand.validate(new PricingContinuationCommand.Scope(c.jarSha256(),bad,c.expiresAt(),c.nodeManifestSha256(),true,false),clock,true));
  }
 }
 @Test void checkoutCannotAuthenticateAsRootControllerOrExecutor(){
  for(long uid:new long[]{0,991,993})assertThrows(IllegalStateException.class,()->PricingContinuationCommand.authenticate(uid,false));
  assertThrows(IllegalStateException.class,RestrictedOperatorRuntime::authenticatePricing);
  assertThrows(IllegalStateException.class,()->ProtectedDeliveryRuntime.authenticatePricing("delivery-executor"));
 }

 @Test void exclusivePublicationUsesUnixOwnershipWithoutOverwriting(@TempDir Path directory) throws Exception {
  Path request=directory.resolve("request.json");
  int uid=(int)Files.getAttribute(directory,"unix:uid");
  int gid=(int)Files.getAttribute(directory,"unix:gid");
  byte[] body={1,2,3};
  PricingContinuationCommand.createExclusiveFile(request,body,0600,uid,gid);
  assertEquals(uid,Files.getAttribute(request,"unix:uid"));
  assertEquals(gid,Files.getAttribute(request,"unix:gid"));
  assertEquals(PosixFilePermissions.fromString("rw-------"),Files.getPosixFilePermissions(request));
  assertThrows(FileAlreadyExistsException.class,()->PricingContinuationCommand.createExclusiveFile(request,new byte[]{9},0600,uid,gid));
  assertArrayEquals(body,Files.readAllBytes(request));
  Path publication=directory.resolve("review.json");
  PricingContinuationCommand.createExclusiveFile(publication,body,0444,uid,gid);
  assertEquals(PosixFilePermissions.fromString("r--r--r--"),Files.getPosixFilePermissions(publication));
  assertThrows(FileAlreadyExistsException.class,()->PricingContinuationCommand.createExclusiveFile(publication,new byte[]{9},0444,uid,gid));
  assertArrayEquals(body,Files.readAllBytes(publication));
  Path unsupported=directory.resolve("unsupported.json");
  assertThrows(IllegalArgumentException.class,()->PricingContinuationCommand.createExclusiveFile(unsupported,body,0666,uid,gid));
  assertFalse(Files.exists(unsupported));
 }
}
