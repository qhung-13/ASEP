package io.github.qhung13.asep.codedelivery;

import java.nio.file.Files;
import java.nio.file.Path;
import io.github.qhung13.asep.integration.Asep48Scope;

/** Root-installed entrypoint authentication; no environment-supplied pins/UIDs. */
public final class VnT16RecoveryRuntime {
    private VnT16RecoveryRuntime(){}
    public record Settings(long serviceUid,long agentUid,String jarSha256,String supervisorSha256,String nodeManifestSha256){}
    public static Settings authenticate(){ return authenticate(false); }
    public static Settings authenticateAsep48(){ return authenticate(true); }
    private static Settings authenticate(boolean asep48){
        try{
            Path install=asep48?Asep48Scope.INSTALL:Path.of("/opt/asep/vn-t16-recovery");
            Path config=asep48?Asep48Scope.CONFIG.resolve("runtime.json"):Path.of("/etc/asep/vn-t16-recovery/runtime.json");
            ProtectedOperatorFiles.hierarchy(install,0);ProtectedOperatorFiles.hierarchy(config.getParent(),0);
            var c=JdbcDeliveryLedger.JSON.readValue(ProtectedOperatorFiles.read(config.getParent(),config,0,4096,false),Settings.class);
            if(c.serviceUid()<=0||c.agentUid()<=0||c.serviceUid()==c.agentUid()||!RestrictedOperatorRuntime.uidsMatch(Files.readString(Path.of("/proc/self/status")),c.serviceUid(),c.agentUid()))throw ControllerEvidenceStore.denied();
            Path jar=install.resolve("asep-backend.jar");
            String location=VnT16RecoveryRuntime.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
            if(!location.equals("jar:nested:"+jar+"/!BOOT-INF/classes/!/")&&!location.equals(jar.toUri().toString()))throw ControllerEvidenceStore.denied();
            if(!ControllerEvidenceStore.digest(ProtectedOperatorFiles.read(install,jar,0,134217728,false)).equals(c.jarSha256())||!ControllerEvidenceStore.digest(ProtectedOperatorFiles.read(install,install.resolve("vn_t16_investigate.py"),0,65536,false)).equals(c.supervisorSha256())||c.nodeManifestSha256()==null||!c.nodeManifestSha256().matches("[0-9a-f]{64}"))throw ControllerEvidenceStore.denied();
            for(String role:java.util.List.of("candidate-controller","delivery-executor")){
                Path file=Path.of("/etc/asep/"+role+".json");var flags=JdbcDeliveryLedger.JSON.readTree(ProtectedOperatorFiles.read(file.getParent(),file,0,16384,false));
                if(!flags.path("liveWritesEnabled").isBoolean()||flags.path("liveWritesEnabled").asBoolean())throw ControllerEvidenceStore.denied();
            }
            if(asep48) {
                Path file=Asep48Scope.CONFIG.resolve("delivery-executor.json");
                var flags=JdbcDeliveryLedger.JSON.readTree(ProtectedOperatorFiles.read(file.getParent(),file,0,16384,false));
                if(!flags.path("liveWritesEnabled").isBoolean()||flags.path("liveWritesEnabled").asBoolean())throw ControllerEvidenceStore.denied();
            }
            ProtectedOperatorFiles.hierarchy(asep48?Asep48Scope.STATE.resolve("candidate"):Path.of("/var/lib/asep-vn-t16-recovery/evidence"),c.serviceUid());
            return c;
        }catch(Exception unsafe){throw new IllegalStateException("VN-T16 protected installation unavailable");}
    }
}
