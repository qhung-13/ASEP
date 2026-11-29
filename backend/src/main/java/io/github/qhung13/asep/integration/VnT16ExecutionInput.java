package io.github.qhung13.asep.integration;

import java.nio.file.Path;
import java.util.Map;
import io.github.qhung13.asep.integration.internal.jira.VnT16IntakeAccess;
import tools.jackson.databind.JsonNode;

/** Narrow Application port for approved normalized input and its verified
 * volatile lifecycle. No external URL, credential value or authority issuer is
 * exposed. The Application coordinator cannot bypass the durable read slot. */
public final class VnT16ExecutionInput {
    private VnT16ExecutionInput(){}
    public record Snapshot(String fingerprint,Path payload){}
    @FunctionalInterface public interface Work {void run(Snapshot snapshot)throws Exception;}
    @FunctionalInterface public interface Input {void collect(Work work)throws Exception;}
    public static void live(Path runtime,Work work)throws Exception{VnT16IntakeAccess.live(runtime,work);}
    public static void check(Path runtime)throws Exception{VnT16IntakeAccess.check(runtime);}
    public static void retire()throws Exception{VnT16IntakeAccess.retire();}
    public static void liveAsep48(Path runtime,Work work)throws Exception{VnT16IntakeAccess.liveAsep48(runtime,work);}
    public static void checkAsep48(Path runtime)throws Exception{VnT16IntakeAccess.checkAsep48(runtime);}
    public static void retireAsep48()throws Exception{VnT16IntakeAccess.retireAsep48();}
    public static JsonNode exchange(Path socket,Map<String,?> body)throws Exception{return VnT16IntakeAccess.exchange(socket,body);}
    public static JsonNode parse(byte[] body){return VnT16IntakeAccess.parse(body);}
}
