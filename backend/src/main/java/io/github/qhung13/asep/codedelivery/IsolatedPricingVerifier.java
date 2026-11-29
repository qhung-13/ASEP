package io.github.qhung13.asep.codedelivery;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs the existing protected oracle in an unprivileged networkless Bubblewrap
 * namespace rooted at an export of the pinned Node image. No Docker access is
 * needed by the service; neither candidate nor agent sees host files/secrets. */
public final class IsolatedPricingVerifier implements VnT16PricingController.Oracle {
    private final Path root, oracle;
    private final long owner;
    public IsolatedPricingVerifier(Path runtime, String manifestSha256, Path oracle) throws Exception {
        this(runtime, manifestSha256, oracle, 0);
    }
    IsolatedPricingVerifier(Path runtime, String manifestSha256, Path oracle, long owner) throws Exception {
        this.root=runtime.resolve("rootfs");this.oracle=oracle;this.owner=owner;
        byte[] manifest=ProtectedOperatorFiles.read(runtime,runtime.resolve("manifest.json"),owner,16*1024*1024,false);
        if(!ControllerEvidenceStore.digest(manifest).equals(manifestSha256) || !ControllerEvidenceStore.digest(ProtectedOperatorFiles.read(oracle.getParent(),oracle,owner,8192,false)).equals(VnT16PricingController.ORACLE))throw denied();
        var expected=new java.util.HashSet<Path>();
        for(var entry:JdbcDeliveryLedger.JSON.readTree(manifest)){
            Path relative=Path.of(entry.path("path").asString()),path=root.resolve(relative).normalize();
            if(relative.isAbsolute()||!path.startsWith(root)||path.equals(root)||!expected.add(path))throw denied();
            String type=entry.path("type").asString();
            if(type.equals("link")){
                if(!Files.isSymbolicLink(path)||!Files.readSymbolicLink(path).toString().equals(entry.path("value").asString())||Files.readSymbolicLink(path).isAbsolute()||!path.getParent().resolve(Files.readSymbolicLink(path)).normalize().startsWith(root))throw denied();
            }else if(type.equals("directory")){
                ProtectedOperatorFiles.directory(path,owner,false);
            }else if(type.equals("file")){
                // The runtime contains large Node binaries. Stream hashing keeps
                // the verifier's preflight bounded independently of image size.
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||((Number)Files.getAttribute(path,"unix:uid",LinkOption.NOFOLLOW_LINKS)).longValue()!=owner
                        ||(((Number)Files.getAttribute(path,"unix:mode",LinkOption.NOFOLLOW_LINKS)).intValue()&0022)!=0)throw denied();
                try(var input=Files.newInputStream(path)){var sha=java.security.MessageDigest.getInstance("SHA-256");input.transferTo(new java.io.OutputStream(){public void write(int b){sha.update((byte)b);}public void write(byte[] b,int o,int n){sha.update(b,o,n);}});if(!java.util.HexFormat.of().formatHex(sha.digest()).equals(entry.path("value").asString()))throw denied();}
            }else throw denied();
        }
        try(var actual=Files.walk(root)){if(!actual.filter(p->!p.equals(root)).collect(java.util.stream.Collectors.toSet()).equals(expected))throw denied();}
    }
    @Override public VnT16PricingController.Result verify(Path source) throws Exception {
        List<String> args=List.of("/usr/bin/bwrap","--unshare-user","--unshare-all","--disable-userns","--die-with-parent","--new-session","--cap-drop","ALL","--clearenv",
            "--ro-bind",root.toString(),"/","--dir","/candidate","--ro-bind",source.toAbsolutePath().toString(),"/candidate/pricing.js","--ro-bind",oracle.toString(),"/oracle.mjs",
            "--chdir","/","/usr/local/bin/node","--no-warnings","--experimental-vm-modules","/oracle.mjs");
        return command(args,Duration.ofSeconds(12),4096);
    }
    public static VnT16PricingController.Result command(List<String> args, Duration timeout, int maximum) throws Exception {
        var builder=new ProcessBuilder(args);builder.environment().clear();builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        var process=builder.start();
        try(var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
            var output=executor.submit(()->{byte[] bytes=process.getInputStream().readNBytes(maximum+1);if(bytes.length>maximum)throw denied();return bytes;});
            try{
                process.getOutputStream().close();
                if(!process.waitFor(timeout.toNanos(),TimeUnit.NANOSECONDS))throw denied();
                return new VnT16PricingController.Result(process.exitValue(),output.get(1,TimeUnit.SECONDS));
            }finally{
                try { stop(process); }
                finally { output.cancel(true); }
            }
        }
    }
    private static void stop(Process process) throws InterruptedException {
        if (!process.isAlive()) return;
        // Stop the observed children while their parent can still reap them.
        // Killing the launcher first loses the relationship to reparented children.
        var children = process.descendants().toList();
        children.reversed().forEach(ProcessHandle::destroyForcibly);
        try {
            if (!children.isEmpty() && process.waitFor(250, TimeUnit.MILLISECONDS)) return;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        if (!process.waitFor(2, TimeUnit.SECONDS)) throw denied();
    }
    private static IllegalStateException denied(){return new IllegalStateException("VN-T16 isolated verifier unavailable");}
}
