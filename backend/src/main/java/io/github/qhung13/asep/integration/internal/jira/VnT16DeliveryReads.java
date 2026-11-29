package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.VnT16DeliveryFreshness;
import io.github.qhung13.asep.integration.Asep48Scope;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

/** Each step is reserved and fsynced before its one GET. An error, lost result,
 * process restart or fingerprint mismatch spends that step permanently. */
public final class VnT16DeliveryReads implements VnT16DeliveryFreshness {
    private final Path root; private final UUID operation; private final String hash,fingerprint;
    private final Clock clock; private final Supplier<byte[]> fetch; private final VnT16JiraReadScope scope;
    public static VnT16DeliveryReads mounted(UUID operation,String hash,String fingerprint) {
        return mounted(Path.of("/run/credentials/asep-vn-t16-delivery@"+operation+".service"),
                Path.of("/var/lib/asep/executor/private/vn-t16-freshness"),operation,hash,fingerprint,new VnT16JiraReadScope());
    }
    public static VnT16DeliveryReads mountedAsep48(String hash,String fingerprint) {
        return mounted(Path.of("/run/credentials").resolve(Asep48Scope.DELIVERY_UNIT),Asep48Scope.STATE.resolve("freshness"),
                Asep48Scope.OPERATION,hash,fingerprint,new VnT16JiraReadScope(Asep48Scope.ISSUE));
    }
    private static VnT16DeliveryReads mounted(Path directory,Path root,UUID operation,String hash,String fingerprint,VnT16JiraReadScope scope) {
        try {
            if(!directory.toString().equals(System.getenv("CREDENTIALS_DIRECTORY")))throw denied();
            String auth=VnT16JiraReader.basicAuthorization(directory.resolve("jira-read.token"));
            if("tmpfs".equals(Files.getFileStore(root).type()))throw denied();
            return new VnT16DeliveryReads(root,operation,hash,fingerprint,Clock.systemUTC(),()->VnT16JiraReader.get(scope.request(),auth,VnT16JiraReadScope.DEADLINE),scope);
        }catch(Exception invalid){throw denied();}
    }
    VnT16DeliveryReads(Path root,UUID operation,String hash,String fingerprint,Clock clock,Supplier<byte[]> fetch) {
        this(root,operation,hash,fingerprint,clock,fetch,new VnT16JiraReadScope());
    }
    VnT16DeliveryReads(Path root,UUID operation,String hash,String fingerprint,Clock clock,Supplier<byte[]> fetch,VnT16JiraReadScope scope) {
        if(operation==null||hash==null||!hash.matches("[0-9a-f]{64}")||fingerprint==null||!fingerprint.matches("[0-9a-f]{64}"))throw denied();
        this.root=root;this.operation=operation;this.hash=hash;this.fingerprint=fingerprint;this.clock=clock;this.fetch=fetch;this.scope=scope;
    }
    public void require(Step step) {
        byte[] body=null;
        try {
            if(step==null)throw denied();
            privateDirectory(root);Path operationRoot=root.resolve(operation.toString());
            if(!Files.exists(operationRoot,LinkOption.NOFOLLOW_LINKS))try{Files.createDirectory(operationRoot,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));sync(root);}catch(FileAlreadyExistsException concurrent){/* validate below */}
            privateDirectory(operationRoot);
            Instant now=clock.instant();
            if(step==Step.DRAFT){
                String push=read(operationRoot.resolve("PUSH.confirmed"));
                String prefix=identity()+" ";if(!push.startsWith(prefix))throw denied();
                Instant at=Instant.parse(push.substring(prefix.length()).strip());
                if(at.isAfter(now)||!at.plusSeconds(300).isAfter(now))throw denied();
            }
            write(operationRoot.resolve(step+".reserved"),identity()+" "+now+"\n");sync(operationRoot);
            body=fetch.get();var snapshot=scope.decode(body);
            if(!fingerprint.equals(snapshot.fingerprint()))throw denied();
            Instant done=clock.instant();if(done.isBefore(now)||!now.plusSeconds(10).isAfter(done))throw denied();
            write(operationRoot.resolve(step+".confirmed"),identity()+" "+done+"\n");sync(operationRoot);
        }catch(Exception rejected){throw denied();}
        finally {if(body!=null)Arrays.fill(body,(byte)0);}
    }
    private String identity(){return "asep.vn-t16.delivery-read.v1 "+operation+" "+hash+" "+fingerprint;}
    private static void privateDirectory(Path p)throws Exception {
        if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)||!Files.getPosixFilePermissions(p).equals(PosixFilePermissions.fromString("rwx------"))||!Files.getOwner(p,LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(Path.of("/proc/self"))))throw denied();
    }
    private static void write(Path p,String value)throws Exception {
        try(var file=FileChannel.open(p,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))){var b=ByteBuffer.wrap(value.getBytes(StandardCharsets.US_ASCII));while(b.hasRemaining())file.write(b);file.force(true);}
    }
    private static String read(Path p)throws Exception {
        if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||!Files.getPosixFilePermissions(p).equals(PosixFilePermissions.fromString("rw-------"))||((Number)Files.getAttribute(p,"unix:nlink",LinkOption.NOFOLLOW_LINKS)).longValue()!=1||!Files.getOwner(p,LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(Path.of("/proc/self"))))throw denied();
        try(var input=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)){byte[] b=input.readNBytes(513);if(b.length>512)throw denied();return new String(b,StandardCharsets.US_ASCII);}
    }
    private static void sync(Path p)throws Exception{try(var c=FileChannel.open(p,StandardOpenOption.READ)){c.force(true);}}
    private static IllegalStateException denied(){return new IllegalStateException("Delivery Jira freshness unavailable; retain spent reservation and reconcile");}
}
