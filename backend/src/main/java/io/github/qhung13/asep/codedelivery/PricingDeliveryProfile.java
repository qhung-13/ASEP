package io.github.qhung13.asep.codedelivery;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryPreparation.*;

/** Fixed VN-T16 pricing shape only. A profile/manifest is not approval or proof.
 * Live callers select the profile from protected installation, never agent flags. */
final class PricingDeliveryProfile {
    static final String PROFILE=VnT16PricingController.PROFILE;
    static final String PATH="src/pricing.js";
    private PricingDeliveryProfile(){}
    static boolean selected(TestProjectDeliveryRequest r){return PROFILE.equals(r.verifierProfileSha256());}
    static void require(Profile p){
        if(!PROFILE.equals(p.profileSha256())||!VnT16PricingController.ORACLE.equals(p.harnessSha256())
            ||!VnT16PricingController.IMAGE.equals(p.imageSha256())||p.minimumTests()!=8||!p.maximumReceiptAge().equals(java.time.Duration.ofSeconds(300)))throw denied();
    }
    record Objects(byte[] source,String blob,String sourceTree){}
    static Objects inspect(TestProjectDeliveryRequest r,Artifacts artifacts){
        if(!selected(r)||!r.baseSha().equals(VnT16PricingController.BASE))throw denied();
        var base=TestProjectDeliveryPreparation.commit(read(artifacts,ObjectType.COMMIT,r.baseSha(),8192));
        var candidate=TestProjectDeliveryPreparation.commit(read(artifacts,ObjectType.COMMIT,r.candidateCommitSha(),8192));
        // Preserve the original model-produced commit exactly. No new commit is
        // manufactured merely to make its message match a delivery operation.
        if(!candidate.tree().equals(r.candidateTreeSha())||!candidate.parents().equals(List.of(r.baseSha()))
            ||!candidate.message().equals("VN-T16 local pricing verification "+r.runId()+"\n")
            ||!base.tree().equals(VnT16PricingController.BASE_TREE))throw denied();
        var before=TestProjectDeliveryPreparation.tree(read(artifacts,ObjectType.TREE,base.tree(),1048576));
        var after=TestProjectDeliveryPreparation.tree(read(artifacts,ObjectType.TREE,candidate.tree(),1048576));
        var oldSrc=entry(before,"src","40000");var newSrc=entry(after,"src","40000");
        var expectedRoot=new ArrayList<>(before);expectedRoot.set(expectedRoot.indexOf(oldSrc),newSrc);
        if(!expectedRoot.equals(after))throw denied();
        var oldFiles=TestProjectDeliveryPreparation.tree(read(artifacts,ObjectType.TREE,oldSrc.sha(),1048576));
        var newFiles=TestProjectDeliveryPreparation.tree(read(artifacts,ObjectType.TREE,newSrc.sha(),1048576));
        var oldPricing=entry(oldFiles,"pricing.js","100644");var newPricing=entry(newFiles,"pricing.js","100644");
        if(!oldPricing.sha().equals(VnT16PricingController.BASE_BLOB)||oldPricing.equals(newPricing))throw denied();
        var expectedFiles=new ArrayList<>(oldFiles);expectedFiles.set(expectedFiles.indexOf(oldPricing),newPricing);
        if(!expectedFiles.equals(newFiles))throw denied();
        byte[] original=read(artifacts,ObjectType.BLOB,oldPricing.sha(),4096),source=read(artifacts,ObjectType.BLOB,newPricing.sha(),4096);
        String old=new String(original,StandardCharsets.UTF_8),text=new String(source,StandardCharsets.UTF_8);
        String anchor="  return price - price * discountPercent;\n";
        if(old.indexOf(anchor)<0||old.indexOf(anchor)!=old.lastIndexOf(anchor))throw denied();
        int at=old.indexOf(anchor);String suffix=old.substring(at+anchor.length());
        if(!text.startsWith(old.substring(0,at))||!text.endsWith(suffix))throw denied();
        String line=text.substring(at,text.length()-suffix.length());
        if(!line.startsWith("  return ")||!line.endsWith(";\n"))throw denied();
        String expression=line.substring(9,line.length()-2);
        if(!Arrays.equals(source,VnT16PricingController.replace(original,expression)))throw denied();
        if(!manifest(r,newPricing.sha(),source).equals(r.manifestSha256()))throw denied();
        return new Objects(source,newPricing.sha(),newSrc.sha());
    }
    static String manifest(TestProjectDeliveryRequest r,String blob,byte[] source){
        return DeliveryIntent.hash(List.of("asep.vn-t16.pricing-delivery-manifest.v1",Long.toString(r.projectId()),
            r.runId().toString(),r.attemptId().toString(),r.baseSha(),r.expectedTargetSha(),r.candidateCommitSha(),r.candidateTreeSha(),
            PATH,"100644",blob,ControllerEvidenceStore.digest(source),VnT16PricingController.ORACLE,VnT16PricingController.IMAGE));
    }
    private static Entry entry(List<Entry> entries,String name,String mode){
        var found=entries.stream().filter(e->e.name().equals(name)&&e.mode().equals(mode)).toList();
        if(found.size()!=1)throw denied();return found.getFirst();
    }
    private static byte[] read(Artifacts a,ObjectType type,String sha,int bound){
        byte[] supplied=a.read(type,sha,bound);if(supplied==null||supplied.length>bound)throw denied();
        byte[] bytes=supplied.clone();if(!TestProjectDeliveryPreparation.gitId(type,bytes).equals(sha))throw denied();return bytes;
    }
    private static IllegalStateException denied(){return new IllegalStateException("Pricing delivery shape unavailable or invalid");}
}
