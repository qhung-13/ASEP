package io.github.qhung13.asep.codedelivery;

import io.github.qhung13.asep.integration.Asep48Scope;
import io.github.qhung13.asep.integration.internal.jira.Asep48DeliveryReadFixture;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

/** Test-classpath-only entry point. Keeps the real installed authorization,
 * receipts, mTLS Go connection and TLS ledger. No external transport is used. */
public final class Asep48DeliveryRehearsal {
    public static void main(String[] args) throws Exception {
        if (!Files.isRegularFile(Path.of("/.dockerenv")) || args.length!=2
                || !args[1].matches("http://127\\.0\\.0\\.1:[0-9]{1,5}")) throw new IllegalArgumentException();
        boolean mutate=args[0].equals("once");
        if(!mutate&&!args[0].equals("reconcile"))throw new IllegalArgumentException();
        var store=Asep48DeliveryCommand.evidence();
        java.util.function.Supplier<GitLabDeliveryAdapter.SendControls> controls=()->new PricingDeliveryControls(store.request(),
                Asep48DeliveryReadFixture.reads(Asep48Scope.STATE.resolve("freshness"),store.request().bodyHash(),
                        Asep48DeliveryCommand.fingerprint(store),()->{
                            try{return Files.readAllBytes(Path.of("/opt/fixture/jira.json"));}
                            catch(java.io.IOException unavailable){throw new IllegalStateException();}
                        }),Asep48Scope.STATE.resolve("faults"),true);
        DeliveryRuntimeCommand.executeAsep48(args[0],store,java.time.Instant.now().plusSeconds(60),URI.create(args[1]),controls);
    }
    private Asep48DeliveryRehearsal() {}
}
