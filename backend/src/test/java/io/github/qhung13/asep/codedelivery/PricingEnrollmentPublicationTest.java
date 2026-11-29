package io.github.qhung13.asep.codedelivery;

import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PricingEnrollmentPublicationTest {
 @TempDir Path root;
 @Test void allSubjectsNeedBoundCurrentObservationAndIndependentRationale()throws Exception{
  var r=new TestProjectDeliveryRequest(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),6,UUID.randomUUID(),"enrollment-fixture",1,"a".repeat(40),"a".repeat(40),"b".repeat(40),"c".repeat(40),"d".repeat(64),UUID.randomUUID(),UUID.randomUUID(),"e".repeat(64),"f".repeat(64));
  var fixture=new ProtectedEnrollmentFixture(root,r);var permit=fixture.enrollment.require(r);
  var observations=new LinkedHashMap<String,byte[]>();var notes=new LinkedHashMap<String,PricingEnrollmentPublication.Note>();
  for(var entry:permit.facts().entrySet()){
   observations.put(entry.getKey(),java.nio.file.Files.readAllBytes(root.resolve("evidence/"+entry.getValue().evidenceSha256()+".json")));
   notes.put(entry.getKey(),new PricingEnrollmentPublication.Note(entry.getValue().provenance(),"DUMMY_ONLY scoped independent assessment rationale",List.of("a".repeat(64))));
  }
  var review=new PricingEnrollmentPublication.Notes(r.bodyHash(),notes);
  assertDoesNotThrow(()->PricingEnrollmentPublication.validate(permit,observations,review,r,fixture.clock.instant()));
  var subjects=new LinkedHashMap<String,PricingEnrollmentPublication.Subject>();
  for(var entry:observations.entrySet())subjects.put(entry.getKey(),new PricingEnrollmentPublication.Subject("VERIFIED",JdbcDeliveryLedger.JSON.readValue(entry.getValue(),ProtectedDeliveryEnrollment.ReadOnlyObservation.class),notes.get(entry.getKey())));
  @SuppressWarnings("unchecked") var values=new LinkedHashMap<String,Object>(JdbcDeliveryLedger.JSON.convertValue(permit,Map.class));values.remove("facts");
  var assessment=new PricingEnrollmentPublication.Assessment(values,subjects);var staged=PricingEnrollmentPublication.assemble(assessment,r,fixture.clock.instant());
  assertEquals(20,staged.size());var stagedPermit=JdbcDeliveryLedger.JSON.readValue(staged.get("permit.json"),ProtectedDeliveryEnrollment.Permit.class);
  assertEquals(permit.inspectionStartedAt(),stagedPermit.inspectionStartedAt());assertEquals(permit.inspectionCompletedAt(),stagedPermit.inspectionCompletedAt());assertEquals(permit.expiresAt(),stagedPermit.expiresAt());
  String subject=subjects.keySet().iterator().next();var saved=subjects.get(subject);subjects.put(subject,new PricingEnrollmentPublication.Subject("UNKNOWN",saved.observation(),saved.review()));
  assertThrows(IllegalStateException.class,()->PricingEnrollmentPublication.assemble(assessment,r,fixture.clock.instant()));subjects.put(subject,saved);
  values.put("requestHash","0".repeat(64));assertThrows(IllegalStateException.class,()->PricingEnrollmentPublication.assemble(assessment,r,fixture.clock.instant()));values.put("requestHash",r.bodyHash());
  assertThrows(IllegalStateException.class,()->PricingEnrollmentPublication.validate(permit,observations,review,r,fixture.clock.instant().plusSeconds(301)));
  var missing=new LinkedHashMap<>(observations);missing.remove(missing.keySet().iterator().next());assertThrows(IllegalStateException.class,()->PricingEnrollmentPublication.validate(permit,missing,review,r,fixture.clock.instant()));
  var bad=new LinkedHashMap<>(observations);bad.put(bad.keySet().iterator().next(),"{}".getBytes());assertThrows(IllegalStateException.class,()->PricingEnrollmentPublication.validate(permit,bad,review,r,fixture.clock.instant()));
  notes.put(notes.keySet().iterator().next(),new PricingEnrollmentPublication.Note("untrusted","no observation",List.of()));assertThrows(IllegalStateException.class,()->PricingEnrollmentPublication.validate(permit,observations,review,r,fixture.clock.instant()));
 }
}
