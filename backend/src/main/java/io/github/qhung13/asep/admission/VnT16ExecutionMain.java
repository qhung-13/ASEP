package io.github.qhung13.asep.admission;

import io.github.qhung13.asep.integration.VnT16ExecutionInput;
import io.github.qhung13.asep.integration.Asep48Scope;
import java.nio.file.Path;

/** Installed protected Application entrypoint; no Spring/public agent endpoint. */
public final class VnT16ExecutionMain {
    private VnT16ExecutionMain(){}
    public static void main(String[] args){
        try{
            if(args.length!=1)throw new IllegalArgumentException();
            switch(args[0]){
                case "run"->VnT16LocalExecution.live(Path.of(System.getenv("RUNTIME_DIRECTORY")));
                case "check"->VnT16LocalExecution.installationCheck(Path.of(System.getenv("RUNTIME_DIRECTORY")));
                case "retire"->VnT16ExecutionInput.retire();
                case "asep48-run"->VnT16LocalExecution.live(runtimeAsep48(),true);
                case "asep48-check"->VnT16LocalExecution.installationCheck(runtimeAsep48(),true);
                case "asep48-retire"->{
                    io.github.qhung13.asep.codedelivery.VnT16RecoveryRuntime.authenticateAsep48();
                    VnT16ExecutionInput.retireAsep48();
                }
                default->throw new IllegalArgumentException();
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();System.exit(1);}
        catch(Exception failure){System.err.println("VN-T16 execution unavailable; reconcile the original run before retry");System.exit(1);}
    }
    private static Path runtimeAsep48(){
        if(!Asep48Scope.RUNTIME.equals(System.getenv("RUNTIME_DIRECTORY")))throw new IllegalArgumentException();
        return Path.of(Asep48Scope.RUNTIME);
    }
}
