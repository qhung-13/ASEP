package io.github.qhung13.asep.codedelivery;

import io.github.qhung13.asep.integration.VnT16DeliveryFreshness;
import java.nio.file.*;
import java.util.UUID;

/** Explicit protected capability supplied only by the installed pricing command.
 * Fault flags never come from an agent/request. Reconciliation constructs NONE. */
final class PricingDeliveryControls implements GitLabDeliveryAdapter.SendControls {
    private final TestProjectDeliveryRequest request;private final VnT16DeliveryFreshness freshness;
    private final Path state;private final long stateOwner;private final boolean loseMrResponse;private boolean suppress;
    PricingDeliveryControls(TestProjectDeliveryRequest request,VnT16DeliveryFreshness freshness,Path state,boolean loseMrResponse){this(request,freshness,state,loseMrResponse,991);}
    PricingDeliveryControls(TestProjectDeliveryRequest request,VnT16DeliveryFreshness freshness,Path state,boolean loseMrResponse,long stateOwner){this.stateOwner=stateOwner;this.request=request;this.freshness=freshness;this.state=state;this.loseMrResponse=loseMrResponse;}
    boolean matchesSuccessorSchedule(TestProjectDeliveryRequest original){return loseMrResponse&&request.equals(original);}
    public void beforeSend(TestProjectDeliveryRequest r,GitLabDeliveryAdapter.Mutation m){
        if(!request.equals(r))throw ProtectedDeliveryRuntime.denied();
        freshness.require(m==GitLabDeliveryAdapter.Mutation.BRANCH_CREATE?VnT16DeliveryFreshness.Step.PUSH:VnT16DeliveryFreshness.Step.DRAFT);
    }
    public void afterMrResponse(){
        if(!loseMrResponse)return;
        mark("mr-response-withheld");suppress=true;
        throw new DeliveryException(DeliveryException.Kind.UNAVAILABLE);
    }
    public boolean observationAvailable(){
        if(!suppress)return true;
        mark("immediate-observation-withheld");suppress=false;return false;
    }
    private void mark(String name){
        try{ProtectedOperatorFiles.directory(state,stateOwner,true);Path op=state.resolve(request.operationId().toString());
            if(!Files.exists(op,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(op,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            ProtectedOperatorFiles.directory(op,stateOwner,true);
            ProtectedCandidateController.write(op.resolve(name+".json"),JdbcDeliveryLedger.JSON.writeValueAsBytes(java.util.Map.of("schema","asep.vn-t16.response-fault.v1","operationId",request.operationId(),"requestHash",request.bodyHash(),"event",name,"observedAt",java.time.Instant.now())));
            try(var directory=java.nio.channels.FileChannel.open(op,StandardOpenOption.READ)){directory.force(true);}
        }catch(Exception error){throw ProtectedDeliveryRuntime.denied();}
    }
}
