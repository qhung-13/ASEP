package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.Asep48Scope;
import io.github.qhung13.asep.integration.VnT16DeliveryFreshness;
import java.nio.file.Path;
import java.time.Clock;
import java.util.function.Supplier;

/** Supplies only the controlled Jira response in the isolated rehearsal. */
public final class Asep48DeliveryReadFixture {
    public static VnT16DeliveryFreshness reads(Path root, String hash, String fingerprint, Supplier<byte[]> response) {
        return new VnT16DeliveryReads(root,Asep48Scope.OPERATION,hash,fingerprint,Clock.systemUTC(),response,
                new VnT16JiraReadScope(Asep48Scope.ISSUE));
    }
    private Asep48DeliveryReadFixture() {}
}
