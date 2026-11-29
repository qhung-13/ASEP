package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.VnT16ExecutionInput;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

/** Controlled transport construction only, absent from the installed JAR. */
public final class VnT16ExecutionInputTestSupport {
    private VnT16ExecutionInputTestSupport(){}
    public static VnT16ExecutionInput.Input input(Path runtime,Path scratch,URI endpoint,String issueKey)throws Exception{
        var attempts=new VnT16JiraAttempts(Files.createDirectory(scratch.resolve("read-state")),Clock.systemUTC());
        var reader=new VnT16JiraReader(attempts,()->VnT16JiraReader.get(HttpRequest.newBuilder(endpoint).header("Accept","application/json").header("Accept-Encoding","identity").GET().build(),"Basic ZHVtbXk=",VnT16JiraReadScope.DEADLINE),new VnT16JiraReadScope(issueKey));
        return work->VnT16IntakeAccess.withReader(runtime,reader,work);
    }
}
