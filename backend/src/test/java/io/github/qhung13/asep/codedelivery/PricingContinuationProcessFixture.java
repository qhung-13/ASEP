package io.github.qhung13.asep.codedelivery;

import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Synthetic cross-language fixture only. The review below is deliberately not
 * an Owner decision or installed publication; only disposable Go issuer roles
 * may consume it. It uses the actual protected pricing oracle and codec. */
public final class PricingContinuationProcessFixture {
 public static void main(String[] args)throws Exception {
  if(args.length!=6||System.getenv("ASEP_FIXTURE_ONLY")==null)throw new IllegalArgumentException();
  Path historical=Path.of(args[0]),base=Path.of(args[1]),output=Path.of(args[2]),node=Path.of(args[3]),oracle=Path.of(args[4]);
  Files.createDirectory(output,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
  var job=JdbcDeliveryLedger.JSON.readValue(Files.readAllBytes(Path.of(args[5])),ProtectedCandidateController.Job.class);
  long uid=((Number)Files.getAttribute(output,"unix:uid")).longValue();
  var old=JdbcDeliveryLedger.JSON.readValue(Files.readAllBytes(historical.resolve(job.runId()+"/evidence.json")),VnT16PricingController.Evidence.class);
  var verifier=new IsolatedPricingVerifier(node,ControllerEvidenceStore.digest(Files.readAllBytes(node.resolve("manifest.json"))),oracle,uid);
  var controller=new PricingDeliveryContinuation(historical,base,output,uid,(source,r)->{
   try{var result=verifier.verify(source);var report=VnT16PricingController.parse(result);return new ProtectedCandidateController.VerificationReport(8,8,0,report.path("failed").asInt(),result.exitCode(),false,ControllerEvidenceStore.digest(result.output()),VnT16PricingController.ORACLE,VnT16PricingController.IMAGE);}
   catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException();}catch(Exception failed){throw new IllegalStateException();}
  },Clock.systemUTC(),uid);
  var store=controller.prepare(job,old.evidenceId());var r=store.request();var v=store.verification(r.verificationReceiptId());
  // Stable fractional timestamp tests Java/Go canonical review hashing too.
  var o=new OwnerApprovalCommand.PricingOwnerReview("asep.vn-t16.owner-pricing-review.v1",r.bodyHash(),"asep.vn-t16.pricing-owner-review.v1","asep_owner_fixture",992,Instant.now(),List.of("exact-candidate-and-scope","percentage-arithmetic","input-guards-preserved","protected-tests","security-and-authority-boundaries"));
  byte[] publication=PricingContinuationCommand.publication(r,store.seal(r.sealReceiptId()),v,o,old,PricingDeliveryProfile.inspect(r,store));
  System.out.write(publication);
 }
}
