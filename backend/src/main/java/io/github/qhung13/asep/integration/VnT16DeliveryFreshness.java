package io.github.qhung13.asep.integration;

import java.util.UUID;
import io.github.qhung13.asep.integration.internal.jira.VnT16DeliveryReads;

/** Java-owned, separately authorized delivery reads. Does not reopen intake or
 * return issue text to Code Delivery, an agent, a log, or durable storage. */
public interface VnT16DeliveryFreshness {
    enum Step { PUSH, DRAFT }
    void require(Step step);
    static VnT16DeliveryFreshness mounted(UUID operation, String requestHash, String fingerprint) {
        return VnT16DeliveryReads.mounted(operation,requestHash,fingerprint);
    }
    static VnT16DeliveryFreshness mountedAsep48(String requestHash,String fingerprint) {
        return VnT16DeliveryReads.mountedAsep48(requestHash,fingerprint);
    }
}
