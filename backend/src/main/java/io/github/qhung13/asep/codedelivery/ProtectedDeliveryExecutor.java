package io.github.qhung13.asep.codedelivery;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryGate.*;

/** One bounded, explicitly constructed delivery invocation. Installed entrypoints
 * supply protected capabilities; owned fixtures use this same assembly with
 * synthetic enrollment, authority and credentials at literal loopback only.
 * No Spring component, public factory or configuration-driven startup exists.
 */
final class ProtectedDeliveryExecutor implements AutoCloseable {
    interface Credentials { String read(String expectedDigest); String write(String expectedDigest); }
    record Context(ControllerEvidenceStore store,TestProjectDeliveryPreparation.Profile profile,
            ProtectedDeliveryEnrollment enrollment,Credentials credentials,DataSource database,
            TrustedEvidenceVerifier authority,DeliveryMessagePump.Channel channel,URI origin,Clock clock,GitLabDeliveryAdapter.SendControls controls) {
        Context(ControllerEvidenceStore store,TestProjectDeliveryPreparation.Profile profile,ProtectedDeliveryEnrollment enrollment,Credentials credentials,DataSource database,
                TrustedEvidenceVerifier authority,DeliveryMessagePump.Channel channel,URI origin,Clock clock){this(store,profile,enrollment,credentials,database,authority,channel,origin,clock,GitLabDeliveryAdapter.SendControls.NONE);}
    }
    private final Context context;
    private final boolean mutation;
    private final TestProjectDeliveryRequest original;
    private final PricingDeliverySuccessor successor;
    private final JdbcPricingSuccessor successorAuthorization;
    private final DeliveryHttpTransport reads,writes;
    private final TestProjectDeliveryCoordinator coordinator;
    private final DeliveryMessagePump pump;

    static ProtectedDeliveryExecutor open(Context context,boolean mutation,boolean liveWritesEnabled){
        if(mutation&&!liveWritesEnabled)throw ProtectedDeliveryRuntime.denied();
        return new ProtectedDeliveryExecutor(context,mutation,context.store().request(),null,null);
    }
    static ProtectedDeliveryExecutor openSuccessor(Context context, boolean liveWritesEnabled,
            TestProjectDeliveryRequest original, PricingDeliverySuccessor successor, String ownerPrincipal) {
        if (!liveWritesEnabled || !successor.request().equals(context.store().request())
                || !(context.controls() instanceof PricingDeliveryControls pricing)
                || !pricing.matchesSuccessorSchedule(original)) throw ProtectedDeliveryRuntime.denied();
        var ledger = new JdbcTestProjectDeliveryLedger(context.database());
        var checkpoint = ledger.find(original.operationId());
        if (!checkpoint.request().equals(original) || !new DeliveryIntentInbox(context.database()).contains(original)) {
            throw ProtectedDeliveryRuntime.denied();
        }
        successor.requireCheckpoint(checkpoint, context.clock());
        return new ProtectedDeliveryExecutor(context,true,original,successor,
                new JdbcPricingSuccessor(context.database(),ownerPrincipal,context.clock()));
    }
    private ProtectedDeliveryExecutor(Context c,boolean mutation,TestProjectDeliveryRequest original,
            PricingDeliverySuccessor successor,JdbcPricingSuccessor successorAuthorization){
        this.context=c;this.mutation=mutation;
        this.original=original;this.successor=successor;this.successorAuthorization=successorAuthorization;
        var request=c.store().request();var enrollment=c.enrollment();
        String enrollmentPin=successor==null?null:successor.enrollmentSha256();
        var permit=mutation?enrollment.require(request,enrollmentPin):null;
        // Recovery never consults enrollment or the write credential.
        String read=c.credentials().read(permit==null?null:permit.readCredentialSha256());
        reads=new DeliveryHttpTransport(c.origin(),Duration.ofSeconds(5),path->{
            if(permit!=null)c.credentials().read(permit.readCredentialSha256());
            return Map.of("PRIVATE-TOKEN",read);
        });
        DeliveryHttpTransport writer=null;
        try{
            var preparation=new TestProjectDeliveryPreparation(c.store(),c.store(),c.profile(),c.clock());
            var ledger=new JdbcTestProjectDeliveryLedger(c.database());
            var inspection=new ProtectedEnrollmentInspection(reads,enrollment,request,c.clock());
            var gate=new TestProjectDeliveryGate((r,i)->{
                var base=successor==null?c.authority().verify(r,i):successorAuthorization.verify(successor,r,i,c.authority());
                if(!base.verified().equals(Set.of(Requirement.OWNER_WRITE_AUTHORIZATION,Requirement.CURRENT_POLICY))
                        ||i.project()==null||i.project().effectiveAccessLevel()!=30)return new Evidence(Set.of(),null);
                preparation.prepare(r);var current=enrollment.require(r,enrollmentPin);
                if(permit==null||!permit.readCredentialSha256().equals(current.readCredentialSha256())
                        ||!permit.writeCredentialSha256().equals(current.writeCredentialSha256()))throw ProtectedDeliveryRuntime.denied();
                c.credentials().read(current.readCredentialSha256());
                var verified=EnumSet.copyOf(base.verified());verified.addAll(ProtectedDeliveryEnrollment.established());
                verified.add(Requirement.SEALED_INDEPENDENTLY_VERIFIED_CANDIDATE);
                return new Evidence(verified,base.ownerGrant());
            },c.clock(),Duration.ofMinutes(5));
            if(mutation){gate.requireBeforeMutation(request,inspection.inspect(request.projectId(),request.targetBranch()));preparation.prepare(request);}
            String write=mutation?c.credentials().write(permit.writeCredentialSha256()):null;
            writer=new DeliveryHttpTransport(c.origin(),Duration.ofSeconds(5),path->{
                if(!mutation||write==null)throw ProtectedDeliveryRuntime.denied();
                var current=enrollment.require(request,enrollmentPin);
                if(!current.writeCredentialSha256().equals(permit.writeCredentialSha256()))throw ProtectedDeliveryRuntime.denied();
                c.credentials().write(current.writeCredentialSha256());
                return path.startsWith("/api/v4/")?Map.of("PRIVATE-TOKEN",write):Map.of("Authorization","Basic "+Base64.getEncoder().encodeToString(("oauth2:"+write).getBytes(StandardCharsets.US_ASCII)));
            });
            var adapter=new GitLabDeliveryAdapter(reads,writer,c.store(),inspection,(r,step)->{
                if(!mutation)throw ProtectedDeliveryRuntime.denied();
                var record=ledger.find(r.operationId());
                if(!record.request().equals(r)||(step==GitLabDeliveryAdapter.Mutation.BRANCH_CREATE?!record.pushClaimed():!record.mrClaimed()))throw ProtectedDeliveryRuntime.denied();
                if(!original.equals(r))throw ProtectedDeliveryRuntime.denied();
                gate.requireBeforeMutation(request,inspection.inspect(r.projectId(),r.targetBranch()));preparation.prepare(request);
            },GitLabDeliveryAdapter.retainIn(ledger,original),mutation?c.controls():GitLabDeliveryAdapter.SendControls.NONE);
            coordinator=new TestProjectDeliveryCoordinator(ledger,(r,i)->{
                if(!original.equals(r))throw ProtectedDeliveryRuntime.denied();
                gate.requireBeforeMutation(request,i);
            },r->{
                if(!original.equals(r))throw ProtectedDeliveryRuntime.denied();
                var prepared=preparation.prepare(request);
                return successor==null?prepared:new TestProjectDeliveryPreparation.Prepared(original,
                        TestProjectDeliveryPreparation.render(original));
            },adapter,adapter);
            pump=new DeliveryMessagePump(c.channel(),new DeliveryIntentInbox(c.database()),ledger);
            writes=writer;
        }catch(RuntimeException failed){reads.close();if(writer!=null)writer.close();throw failed;}
    }
    TestProjectDeliveryRecord run(){
        if(!mutation)return coordinator.reconcileOnly(original);
        if(successor!=null)return coordinator.runSuccessor(original,successor,successorAuthorization,context.clock());
        pump.receiveOne();
        if(!new DeliveryIntentInbox(context.database()).contains(original))throw ProtectedDeliveryRuntime.denied();
        return coordinator.runOnce(original);
    }
    int publishOutcomes(){return pump.publishOutcomes(original.operationId(),100);}
    @Override public void close(){try{writes.close();}finally{reads.close();}}
}
