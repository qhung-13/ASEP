package io.github.qhung13.asep.codedelivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class VnT16PricingControllerTest {
    @TempDir Path root;
    Path base()throws Exception{
        Path dir=Files.createDirectory(root.resolve("base"));
        var objects=JdbcDeliveryLedger.JSON.readTree(getClass().getResourceAsStream("/acceptance/vn-t16/base-objects.json"));
        for(String name:java.util.List.of("base.commit","base.tree","src.tree","pricing.js")){
            Files.write(dir.resolve(name),Base64.getDecoder().decode(objects.path(name).asString()));
            Files.setPosixFilePermissions(dir.resolve(name),PosixFilePermissions.fromString("r--r--r--"));
        }
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"));return dir;
    }
    @Test void fixedProfileCannotBecomeVnT14DeliveryOrMintWithoutIndependentTests()throws Exception{
        Path base=base(),evidence=Files.createDirectory(root.resolve("evidence"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        long uid=((Number)Files.getAttribute(root,"unix:uid")).longValue();
        var controller=new VnT16PricingController(base,evidence,uid,Clock.systemUTC(),p->{throw new IllegalStateException("independent verifier unavailable");},uid);
        UUID run=UUID.randomUUID(),attempt=UUID.randomUUID(),task=UUID.randomUUID();
        assertThrows(IllegalStateException.class,()->controller.sealAndVerify(run,attempt,task,3,"a".repeat(64),"price - price * discountPercent / 100"));
        Path batch=evidence.resolve(run.toString());
        assertTrue(Files.isRegularFile(batch.resolve("objects/pricing.js")));
        assertFalse(Files.exists(batch.resolve("evidence.json")));
        assertThrows(Exception.class,()->controller.sealAndVerify(run,attempt,task,3,"a".repeat(64),"price - price * discountPercent / 100")); // no overwrite/refresh
        assertThrows(IllegalStateException.class,()->controller.sealAndVerify(UUID.randomUUID(),attempt,task,5,"a".repeat(64),"price - price * discountPercent / 100"));
        assertEquals("a745d9952b75ec71f69ce82055de779d0e37e619c7974c8bacc6c3fc813f6e40",VnT16PricingController.PROFILE);
    }
    @Test void changedSourceAndOutOfScopeExpressionsFailBeforeTesting()throws Exception{
        byte[] base=Files.readAllBytes(base().resolve("pricing.js"));
        for(String bad:java.util.List.of("process.exit()","price - price * discountPercent","price /* discountPercent */","price++ + discountPercent","price - discountPercent;"))
            assertThrows(IllegalStateException.class,()->VnT16PricingController.replace(base,bad));
        byte[] changed=VnT16PricingController.replace(base,"price - price * discountPercent / 100");
        assertNotEquals(new String(base),new String(changed));
        assertEquals(new String(base).replace("  return price - price * discountPercent;\n","  return price - price * discountPercent / 100;\n"),new String(changed));
    }
    @Test void runtimeCannotAuthenticateFromCheckoutOrCallerFlags(){
        assertThrows(IllegalStateException.class,VnT16RecoveryRuntime::authenticate);
    }
}
