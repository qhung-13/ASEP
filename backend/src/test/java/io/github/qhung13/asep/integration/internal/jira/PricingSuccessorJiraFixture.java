package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.VnT16DeliveryFreshness;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled response with the same durable reservations as the protected caller. */
public final class PricingSuccessorJiraFixture {
    private PricingSuccessorJiraFixture() {}

    public static VnT16DeliveryFreshness reader(Path root, UUID operation, String successorHash,
            Clock clock, AtomicInteger gets) {
        byte[] fixture=VnT16JiraReadScopeTest.ISSUE.getBytes(StandardCharsets.UTF_8);
        var fingerprint=new VnT16JiraReadScope().decode(fixture).fingerprint();
        return new VnT16DeliveryReads(root,operation,successorHash,fingerprint,clock,()->{
            gets.incrementAndGet();
            return fixture.clone();
        });
    }
}
