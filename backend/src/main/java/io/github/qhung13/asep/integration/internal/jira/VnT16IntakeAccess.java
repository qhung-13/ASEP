package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.VnT16ExecutionInput;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** Internal implementation of the public intake lifecycle port. */
public final class VnT16IntakeAccess {
    private VnT16IntakeAccess(){}
    public static void live(Path runtime,VnT16ExecutionInput.Work work)throws Exception{
        withReader(runtime,VnT16JiraReader.fromRecoveryCredential(),work);
    }
    public static void liveAsep48(Path runtime,VnT16ExecutionInput.Work work)throws Exception{
        withReader(runtime,VnT16JiraReader.fromExecutionCredential(true),work);
    }
    static void withReader(Path runtime,VnT16JiraReader reader,VnT16ExecutionInput.Work work)throws Exception{
        try{
            var snapshot=reader.admission();
            if(!Set.of("Bug","Task").contains(snapshot.issueType())||!Set.of("To Do","In Progress").contains(snapshot.status()))throw new IOException("Ineligible fixture issue");
            VnT16IntakeWorkspace.run(runtime,snapshot,payload->{
                try{work.run(new VnT16ExecutionInput.Snapshot(snapshot.fingerprint(),payload));}
                catch(InterruptedException interrupted){throw interrupted;}
                catch(IOException unavailable){throw unavailable;}
                catch(Exception failed){throw new IOException("VN-T16 Application handoff failed");}
            });
        }finally{reader.retireIfStarted();}
    }
    public static void check(Path runtime)throws Exception{
        VnT16IntakeWorkspace.requireVolatileDirectory(runtime);
        VnT16JiraReader.basicAuthorization(Path.of(System.getenv("CREDENTIALS_DIRECTORY")).resolve("jira-read.token"));
        VnT16JiraAttempts.serviceDirectory("/var/lib/asep-vn-t16-recovery");
    }
    public static void retire()throws Exception{
        VnT16JiraReader.executionAttempts(false).retireIfStarted();
    }
    public static void checkAsep48(Path runtime)throws Exception{
        VnT16IntakeWorkspace.requireVolatileDirectory(runtime);
        VnT16JiraReader.fromExecutionCredential(true);
    }
    public static void retireAsep48()throws Exception{
        VnT16JiraReader.executionAttempts(true).retireIfStarted();
    }
    public static JsonNode exchange(Path socket,Map<String,?> request)throws Exception{
        return new VnT16WorkflowAdmission(socket).exchangeObjects(request);
    }
    public static JsonNode parse(byte[] body){
        if(body.length>8192)throw JiraIssueJson.invalid();return JiraIssueJson.parse(body);
    }
}
