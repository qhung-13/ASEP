package io.github.qhung13.asep.integration.internal.jira;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.qhung13.asep.integration.VnT16DeliveryFreshness.Step.*;

class VnT16DeliveryReadsTest {
 @TempDir Path root;
 final UUID op=UUID.randomUUID();final String hash="a".repeat(64);
 final byte[] issue=VnT16JiraReadScopeTest.ISSUE.getBytes(java.nio.charset.StandardCharsets.UTF_8);
 final String fp=new VnT16JiraReadScope().decode(issue).fingerprint();
 final AtomicInteger calls=new AtomicInteger();
 Clock clock=Clock.fixed(Instant.parse("2026-11-25T00:00:00Z"),ZoneOffset.UTC);
 VnT16DeliveryReads reader(java.util.function.Supplier<byte[]> fetch)throws Exception {Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwx------"));return new VnT16DeliveryReads(root,op,hash,fp,clock,fetch);}
 byte[] fetch(){calls.incrementAndGet();return issue.clone();}
 @Test void exactTwoReadsAndRestartCannotReplenish()throws Exception{
  reader(this::fetch).require(PUSH);assertEquals(1,calls.get());
  assertThrows(IllegalStateException.class,()->reader(this::fetch).require(PUSH));
  reader(this::fetch).require(DRAFT);assertEquals(2,calls.get());
  assertThrows(IllegalStateException.class,()->reader(this::fetch).require(DRAFT));assertEquals(2,calls.get());
  assertFalse(Files.exists(root.resolve("jira-attempts")));assertFalse(Files.exists(root.resolve("jira-investigation-read")));
 }
 @Test void reservePrecedesSendAndUnknownNeverRetries()throws Exception{
  var read=reader(()->{calls.incrementAndGet();assertTrue(Files.exists(root.resolve(op+"/PUSH.reserved")));throw new IllegalStateException();});
  assertThrows(IllegalStateException.class,()->read.require(PUSH));assertThrows(IllegalStateException.class,()->reader(this::fetch).require(PUSH));assertEquals(1,calls.get());
  assertThrows(IllegalStateException.class,()->reader(this::fetch).require(DRAFT));assertEquals(1,calls.get());
 }
 @Test void changedTextSpendsAttemptAndCopiesAreNotRetained()throws Exception{
  byte[] changed=VnT16JiraReadScopeTest.ISSUE.replace("Fake pricing task","Changed").getBytes(java.nio.charset.StandardCharsets.UTF_8);
  assertThrows(IllegalStateException.class,()->reader(()->changed).require(PUSH));assertArrayEquals(new byte[changed.length],changed);
  assertFalse(Files.exists(root.resolve(op+"/PUSH.confirmed")));assertThrows(IllegalStateException.class,()->reader(this::fetch).require(PUSH));assertEquals(0,calls.get());
 }
 @Test void staleOrCrossRequestPushCannotAuthorizeDraft()throws Exception{
  reader(this::fetch).require(PUSH);clock=Clock.offset(clock,Duration.ofSeconds(301));
  assertThrows(IllegalStateException.class,()->reader(this::fetch).require(DRAFT));assertEquals(1,calls.get());
  var wrong=new VnT16DeliveryReads(root,op,"b".repeat(64),fp,Clock.systemUTC(),this::fetch);
  assertThrows(IllegalStateException.class,()->wrong.require(DRAFT));assertEquals(1,calls.get());
 }
 @Test void oversizedOrSlowResponseIsSpent()throws Exception{
  assertThrows(IllegalStateException.class,()->reader(()->new byte[16385]).require(PUSH));
  assertThrows(IllegalStateException.class,()->reader(this::fetch).require(PUSH));assertEquals(0,calls.get());
 }
}
