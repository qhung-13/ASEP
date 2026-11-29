package io.github.qhung13.asep.codedelivery;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Clock;
import java.util.Arrays;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** Explicit human-only installed CLI, not a Spring endpoint, autonomous worker or agent tool.
 * Default execution from the repository/agent UID is denied before issuer credential access.
 */
public final class OwnerApprovalCommand {
    private OwnerApprovalCommand() {}
    public static void main(String[] args) {
        try {
            if (args.length!=3 || !java.util.Set.of("approve","revoke","review-pricing","approve-pricing","revoke-pricing","review-pricing-successor","review-asep48","approve-asep48").contains(args[0])) throw new IllegalArgumentException();
            var console=System.console();
            if (console==null) throw new IllegalStateException();
            boolean successor=args[0].equals("review-pricing-successor");
            boolean asep48=args[0].endsWith("-asep48");
            boolean pricing=args[0].endsWith("-pricing")||successor,review=args[0].startsWith("review-");
            var policy=asep48?RestrictedOperatorRuntime.authenticateAsep48():pricing?RestrictedOperatorRuntime.authenticatePricing():RestrictedOperatorRuntime.authenticate();
            boolean revoke=args[0].startsWith("revoke");
            int validity=Integer.parseInt(args[2]);
            if (validity<1 || validity>(review?300:3600)) throw new IllegalArgumentException();
            Path input=Path.of(args[1]).toAbsolutePath().normalize();
            if(asep48&&!input.equals(Asep48DeliveryCommand.REQUEST))throw new IllegalStateException();
            // The human imports untrusted request bytes into an operator-owned review inbox.
            // Protected ancestors prevent the agent swapping a file for a FIFO during review.
            ProtectedOperatorFiles.hierarchy(input.getParent(),policy.operatorUid());
            byte[] body=ProtectedOperatorFiles.read(input.getParent(),input,policy.operatorUid(),8192,true);
            var request=JdbcDeliveryLedger.JSON.readValue(body,TestProjectDeliveryRequest.class);
            if(successor&&!input.equals(PricingSuccessorCommand.operatorRequest(request.operationId())))throw new IllegalStateException();
            var evidence=asep48?Asep48DeliveryCommand.evidence():new ControllerEvidenceStore(successor?PricingSuccessorCommand.EVIDENCE:policy.evidenceRoot(),
                policy.evidenceUid(),request.operationId());
            if(!evidence.request().equals(request))throw new IllegalStateException();
            var preparation=new TestProjectDeliveryPreparation(evidence,evidence,policy.profile(),Clock.systemUTC());
            // Revocation remains available after receipt expiry or verifier outage; it cannot create authority.
            if (!revoke) preparation.prepare(request);
            if (asep48&&!review) {
                Asep48DeliveryCommand.approvalDeadline(evidence);
                console.printf("FIXTURE-48: one source-branch push and one Draft MR. Two separate Jira freshness GETs. Lose the MR response and one immediate observation, then reconcile only by GET.%n");
            }
            console.printf("%s%n",review(request,validity,revoke));
            if(review){
                var shape=PricingDeliveryProfile.inspect(request,evidence);
                console.printf("Independent pricing rubric: exact candidate/scope; percentage arithmetic; unchanged input guards; protected tests; security/authority boundaries.%nExact candidate source:%n%s%n",new String(shape.source(),StandardCharsets.UTF_8));
            }
            String challenge=(review?"REVIEW ":revoke?"REVOKE ":"APPROVE ")+request.bodyHash();
            String answer=console.readLine("Type %s to confirm: ",challenge);
            if (!challenge.equals(answer)) throw new IllegalStateException();
            if (!revoke) preparation.prepare(request); // Rehash/revalidate after the human review window.
            if (asep48&&!review) {
                var remaining=java.time.Duration.between(Clock.systemUTC().instant(),Asep48DeliveryCommand.approvalDeadline(evidence)).toSeconds();
                if(remaining<15)throw new IllegalStateException();
                validity=(int)Math.min(validity,remaining);
            }
            byte[] secret=ProtectedOperatorFiles.read(policy.passwordFile().getParent(),policy.passwordFile(),policy.operatorUid(),4096,true);
            try {
                String password=new String(secret,StandardCharsets.US_ASCII);
                if(password.endsWith("\n")) password=password.substring(0,password.length()-1);
                if(password.isEmpty() || password.chars().anyMatch(c->c<33 || c>126)) throw new IllegalStateException();
                if(review){
                    String principal;java.time.Instant reviewedAt;
                    try(var db=new OperatorDataSource(policy,password).getConnection();var query=db.createStatement();var row=query.executeQuery("SELECT session_user,current_user,clock_timestamp()")){
                        if(!row.next()||!row.getString(1).equals(policy.databaseLogin())||!row.getString(1).equals(row.getString(2)))throw new IllegalStateException();principal=row.getString(1);reviewedAt=row.getTimestamp(3).toInstant();
                    }
                    if(!principal.equals("asep_owner_fixture")||policy.operatorUid()!=992)throw new IllegalStateException();
                    var decision=new PricingOwnerReview("asep.vn-t16.owner-pricing-review.v1",request.bodyHash(),"asep.vn-t16.pricing-owner-review.v1",principal,policy.operatorUid(),reviewedAt,java.util.List.of("exact-candidate-and-scope","percentage-arithmetic","input-guards-preserved","protected-tests","security-and-authority-boundaries"));
                    Path output=input.getParent().resolve("pricing-review-"+request.operationId()+".json");
                    byte[] decisionBytes=JdbcDeliveryLedger.JSON.writeValueAsBytes(decision);
                    try(var file=java.nio.channels.FileChannel.open(output,java.util.Set.of(java.nio.file.StandardOpenOption.CREATE_NEW,java.nio.file.StandardOpenOption.WRITE,java.nio.file.LinkOption.NOFOLLOW_LINKS),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))){var buffer=java.nio.ByteBuffer.wrap(decisionBytes);while(buffer.hasRemaining())file.write(buffer);file.force(true);}
                    try(var parent=java.nio.channels.FileChannel.open(output.getParent(),java.nio.file.StandardOpenOption.READ)){parent.force(true);}
                    console.printf("Independent Owner review recorded for exact request; no grant or GitLab action issued.%n");return;
                }
                var authority=new OwnerGrantAuthority(new OperatorDataSource(policy,password),policy.databaseLogin());
                var receipt=revoke?authority.revoke(request):authority.approve(request,validity);
                console.printf("Grant %s; issued by database principal %s; expires %s; revoked %s%n",
                        receipt.grantId(),receipt.actor(),receipt.expiresAt(),receipt.revokedAt()!=null);
            } finally { Arrays.fill(secret,(byte)0); }
        } catch (Exception denied) {
            System.err.println("Owner approval unavailable/denied; inspect the exact grant audit before retrying an uncertain database outcome.");
            System.exit(1);
        }
    }
    static void approveSuccessor(PricingDeliverySuccessor successor,TestProjectDeliveryPreparation preparation) throws Exception {
        var policy=RestrictedOperatorRuntime.authenticatePricing();
        var console=System.console();
        if(console==null||policy.operatorUid()!=992||!policy.databaseLogin().equals("asep_owner_fixture"))throw new IllegalStateException();
        var request=successor.request();
        preparation.prepare(request);
        successor.requireCurrent(Clock.systemUTC());
        console.printf("%s%nOriginal request: %s%nOriginal Java revision: %d%n"
            +"Two Jira FIXTURE-47 GETs, one before each send, each capped at 10 seconds and 16 KiB.%n"
            +"One first source-branch push, then one Draft MR. Withhold the successful MR response and one immediate observation. Reconcile the same operation by GET.%n"
            +"Enrollment SHA-256: %s%nIndependent review SHA-256: %s%nExpires: %s%nSuccessor request hash: %s%n",
            review(request,300,false),successor.originalRequestHash(),successor.ledgerRevision(),
            successor.enrollmentSha256(),successor.reviewSha256(),successor.expiresAt(),successor.bodyHash());
        var answer=console.readLine("Type APPROVE %s to confirm: ",successor.bodyHash());
        if(!("APPROVE "+successor.bodyHash()).equals(answer))throw new IllegalStateException();
        preparation.prepare(request);
        byte[] secret=ProtectedOperatorFiles.read(policy.passwordFile().getParent(),policy.passwordFile(),policy.operatorUid(),4096,true);
        try {
            String password=new String(secret,StandardCharsets.US_ASCII).stripTrailing();
            if(password.isEmpty()||password.chars().anyMatch(c->c<33||c>126))throw new IllegalStateException();
            new JdbcPricingSuccessor(new OperatorDataSource(policy,password),policy.databaseLogin(),Clock.systemUTC()).approve(successor,answer);
        } finally { Arrays.fill(secret,(byte)0); }
        console.printf("APPROVED successor %s; original operation retained.%n",successor.bodyHash());
    }
    record PricingOwnerReview(String schema,String requestHash,String rubric,String principal,long reviewerUid,java.time.Instant reviewedAt,java.util.List<String> checks){}
    static String review(TestProjectDeliveryRequest request,int seconds,boolean revoke) {
        if(PricingDeliveryProfile.selected(request))return "Exact VN-T16 pricing request\nProject: 87786140 qhung-13/asep-m01-sandbox\nOperation: "+request.operationId()+"\nRun/producer/version: "+request.runId()+" / "+request.attemptId()+" / "+request.runVersion()+"\nSource: "+request.sourceBranch()+"\nTarget: main (Draft MR only; no main push/merge/approval)\nCandidate commit/tree: "+request.candidateCommitSha()+" / "+request.candidateTreeSha()+"\nOnly changed file: src/pricing.js\nManifest: "+request.manifestSha256()+"\nSeal/test receipts: "+request.sealReceiptId()+" / "+request.verificationReceiptId()+"\nPolicy/epoch: "+request.policyId()+" / "+request.policyEpoch()+"\nCanonical request hash: "+request.bodyHash()+"\nIndependent review is separate from delivery authorization; CI remains separately observed.";
        return (revoke?"REVOKE":"APPROVE")+" exact sandbox Owner grant only\nProject: "+request.projectId()+" qhung-13/asep-m01-sandbox"
                +"\nOperation: "+request.operationId()+"\nRun/attempt/version: "+request.runId()+" / "+request.attemptId()+" / "+request.runVersion()
                +"\nSource: "+request.sourceBranch()+"\nTarget: main (no direct push, merge or approval)\nBase/expected target: "+request.baseSha()
                +"\nCandidate commit/tree: "+request.candidateCommitSha()+" / "+request.candidateTreeSha()+"\nManifest: "+request.manifestSha256()
                +"\nSeal/verification receipts: "+request.sealReceiptId()+" / "+request.verificationReceiptId()+"\nVerifier profile: "+request.verifierProfileSha256()
                +"\nPolicy/epoch: "+request.policyId()+" / "+request.policyEpoch()+"\nSafe-CI profile reference (not proof): "+request.safeCiProfileSha256()
                +"\nValidity seconds: "+seconds+"\nCanonical request hash: "+request.bodyHash()+"\nOnly changed file: "+request.probePath()
                +"\nExact probe content:\n"+new String(TestProjectDeliveryPreparation.probeContent(request.operationId()),StandardCharsets.US_ASCII)
                +"Workflow, safe-CI, credentials and every delivery gate remain independently mandatory.";
    }
    private static final class OperatorDataSource implements DataSource {
        private final RestrictedOperatorRuntime.Policy policy; private final String password;
        OperatorDataSource(RestrictedOperatorRuntime.Policy policy,String password) { this.policy=policy;this.password=password; }
        @Override public Connection getConnection() throws SQLException {
            var properties=new Properties(); properties.setProperty("user",policy.databaseLogin());properties.setProperty("password",password);
            properties.setProperty("sslmode","verify-full");properties.setProperty("sslrootcert",policy.databaseCa().toString());
            properties.setProperty("connectTimeout","3");properties.setProperty("socketTimeout","5");
            properties.setProperty("options","-c statement_timeout=4000 -c lock_timeout=3000");
            return DriverManager.getConnection(policy.databaseUrl(),properties);
        }
        @Override public Connection getConnection(String user,String password) throws SQLException { throw new SQLFeatureNotSupportedException(); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter value) throws SQLException { throw new SQLFeatureNotSupportedException(); }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 3; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T>T unwrap(Class<T> type) throws SQLException { throw new SQLFeatureNotSupportedException(); }
        @Override public boolean isWrapperFor(Class<?> type) { return false; }
    }
}
