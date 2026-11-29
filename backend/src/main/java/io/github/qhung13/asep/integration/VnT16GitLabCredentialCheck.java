package io.github.qhung13.asep.integration;

import io.github.qhung13.asep.integration.internal.gitlab.PricingCredentialInspection;
import java.time.Instant;

/** Explicit GET-only operational check, never enrollment or write permission. */
public final class VnT16GitLabCredentialCheck {
 private VnT16GitLabCredentialCheck(){}
 public static void run(){PricingCredentialInspection.run();}
 public static void runSuccessor(Instant windowStart,Instant windowEnd,boolean fresh){
  PricingCredentialInspection.runSuccessor(windowStart,windowEnd,fresh);
 }
 public static void runAsep48(Instant windowStart,Instant windowEnd){
  PricingCredentialInspection.runAsep48(windowStart,windowEnd);
 }
}
