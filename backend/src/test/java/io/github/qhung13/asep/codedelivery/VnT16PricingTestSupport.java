package io.github.qhung13.asep.codedelivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

/** Disposable-fixture construction only; absent from the installed application. */
public final class VnT16PricingTestSupport {
    private VnT16PricingTestSupport(){}
    public static VnT16PricingController controller(Path base,Path evidence,Path runtime,Path oracle)throws Exception{
        return controller(base,evidence,runtime,oracle,((Number)Files.getAttribute(base,"unix:uid")).longValue());
    }
    public static VnT16PricingController controller(Path base,Path evidence,Path runtime,Path oracle,long runtimeOwner)throws Exception{
        long uid=((Number)Files.getAttribute(base,"unix:uid")).longValue();
        String manifest=ControllerEvidenceStore.digest(Files.readAllBytes(runtime.resolve("manifest.json")));
        return new VnT16PricingController(base,evidence,uid,Clock.systemUTC(),new IsolatedPricingVerifier(runtime,manifest,oracle,runtimeOwner),uid);
    }
}
