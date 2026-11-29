package io.github.qhung13.asep.codedelivery;

import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Publishes only a separately collected and reviewed enrollment assessment.
 * No collector, inference of safety, token administration, HTTP or fabricated
 * defaults. Uses the existing 18-subject contract without changing its gates. */
final class PricingEnrollmentPublication {
    static final Set<String> COUNTS=Set.of("protected-branches","project-group-instance-runners","variable-metadata-all-levels","environments-deployment-capabilities","source-push-ci-behavior");
    record Note(String collector,String rationale,List<String> sources){}
    record Notes(String requestHash,Map<String,Note> subjects){}
    record Subject(String status,ProtectedDeliveryEnrollment.ReadOnlyObservation observation,Note review){}
    record Assessment(Map<String,Object> permit,Map<String,Subject> subjects){}
    static Map<String,byte[]> assemble(Assessment assessment,TestProjectDeliveryRequest r,Instant now)throws Exception {
        if(assessment==null||assessment.permit()==null||assessment.permit().containsKey("facts")||assessment.subjects()==null||!assessment.subjects().keySet().equals(ProtectedDeliveryEnrollment.REQUIRED))throw denied();
        var observations=new LinkedHashMap<String,byte[]>();var facts=new LinkedHashMap<String,ProtectedDeliveryEnrollment.Fact>();var notes=new LinkedHashMap<String,Note>();
        for(var entry:assessment.subjects().entrySet()){
            var item=entry.getValue();if(item==null||item.observation()==null)throw denied();
            byte[] bytes=JdbcDeliveryLedger.JSON.writeValueAsBytes(item.observation());
            observations.put(entry.getKey(),bytes);facts.put(entry.getKey(),new ProtectedDeliveryEnrollment.Fact(item.status(),ControllerEvidenceStore.digest(bytes),item.observation().collector()));notes.put(entry.getKey(),item.review());
        }
        var values=new LinkedHashMap<>(assessment.permit());values.put("facts",facts);
        byte[] permitBytes=JdbcDeliveryLedger.JSON.writeValueAsBytes(values);var permit=JdbcDeliveryLedger.JSON.readValue(permitBytes,ProtectedDeliveryEnrollment.Permit.class);
        var review=new Notes(r.bodyHash(),notes);validate(permit,observations,review,r,now);
        var files=new LinkedHashMap<String,byte[]>();for(byte[] bytes:observations.values())files.put("evidence/"+ControllerEvidenceStore.digest(bytes)+".json",bytes);
        files.put("review-notes.json",JdbcDeliveryLedger.JSON.writeValueAsBytes(review));files.put("permit.json",permitBytes);return files;
    }
    static void initialize(UUID operation)throws Exception{
        Path root=PricingContinuationCommand.OPERATOR.resolve("review/vn-t16");ProtectedOperatorFiles.hierarchy(root,992);
        initialize(root.resolve(operation.toString()));
    }
    static void initialize(Path input)throws Exception{
        ProtectedOperatorFiles.hierarchy(input.getParent(),992);
        for(Path path:List.of(input,input.resolve("evidence"),input.resolve("raw"))){
            if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(path,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            ProtectedOperatorFiles.directory(path,992,true);
        }
        System.out.println("INITIALIZED: private operation staging only; no assessment/evidence/approval defaults");
    }
    static void stage(ControllerEvidenceStore store)throws Exception{
        stage(store,PricingContinuationCommand.OPERATOR.resolve("review/vn-t16/"+store.request().operationId()));
    }
    static void stage(ControllerEvidenceStore store,Path input)throws Exception{
        var r=store.request();ProtectedOperatorFiles.hierarchy(input,992);
        var assessment=JdbcDeliveryLedger.JSON.readValue(owned(input,input.resolve("assessment.json"),1048576),Assessment.class);
        var files=assemble(assessment,r,Instant.now());
        for(String path:files.keySet())if(Files.exists(input.resolve(path),LinkOption.NOFOLLOW_LINKS))throw denied();
        for(var entry:files.entrySet())PricingContinuationCommand.exclusive(input.resolve(entry.getKey()),entry.getValue(),0600,992,969);
        System.out.println("STAGED: explicitly reviewed current observations; original collection timestamps retained; root publication still required");
    }
    static void validate(ProtectedDeliveryEnrollment.Permit p,Map<String,byte[]> observations,Notes notes,TestProjectDeliveryRequest r,Instant now){
        ProtectedDeliveryEnrollment.validate(p,r,now);
        if(!observations.keySet().equals(ProtectedDeliveryEnrollment.REQUIRED)||notes==null||!r.bodyHash().equals(notes.requestHash())||notes.subjects()==null||!notes.subjects().keySet().equals(ProtectedDeliveryEnrollment.REQUIRED))throw denied();
        for(var subject:observations.keySet()){
            byte[] bytes=observations.get(subject);var fact=p.facts().get(subject);
            if(!ControllerEvidenceStore.digest(bytes).equals(fact.evidenceSha256()))throw denied();
            var observation=JdbcDeliveryLedger.JSON.readValue(bytes,ProtectedDeliveryEnrollment.ReadOnlyObservation.class);
            ProtectedDeliveryEnrollment.validateObservation(observation,subject,fact,p);
            if(observation.itemCount()!=null&&(observation.itemCount()<0||observation.itemCount()>100000)||COUNTS.contains(subject)&&observation.itemCount()==null)throw denied();
            var note=notes.subjects().get(subject);
            if(note==null||!fact.provenance().equals(note.collector())||note.rationale()==null||note.rationale().length()<20||note.rationale().length()>8192||note.sources()==null||note.sources().isEmpty()||note.sources().size()>100)throw denied();
            for(String source:note.sources())if(source==null||!source.matches("[0-9a-f]{64}"))throw denied();
        }
    }
    static void publish(ControllerEvidenceStore store)throws Exception{
        publish(store,PricingContinuationCommand.OPERATOR.resolve("review/vn-t16/"+store.request().operationId()),
            PricingContinuationCommand.ROOT.resolve("enrollment"));
    }
    static void publish(ControllerEvidenceStore store,Path input,Path target)throws Exception{
        publish(store,input,target,Path.of("/var/lib/asep/executor/private"));
    }
    static void publish(ControllerEvidenceStore store,Path input,Path target,Path credentials)throws Exception{
        var r=store.request();
        ProtectedOperatorFiles.hierarchy(input,992);
        byte[] permitBytes=owned(input,input.resolve("permit.json"),16384);
        var p=JdbcDeliveryLedger.JSON.readValue(permitBytes,ProtectedDeliveryEnrollment.Permit.class);
        byte[] notesBytes=owned(input,input.resolve("review-notes.json"),1048576);
        var notes=JdbcDeliveryLedger.JSON.readValue(notesBytes,Notes.class);var observations=new LinkedHashMap<String,byte[]>();var sources=new HashSet<String>();
        ProtectedDeliveryEnrollment.validate(p,r,Instant.now());
        int rawBytes=0;
        for(var subject:ProtectedDeliveryEnrollment.REQUIRED){
            var fact=p.facts().get(subject);observations.put(subject,owned(input,input.resolve("evidence/"+fact.evidenceSha256()+".json"),65536));
        }
        validate(p,observations,notes,r,Instant.now());
        for(var note:notes.subjects().values())for(String digest:note.sources())if(sources.add(digest)){
            byte[] raw=owned(input,input.resolve("raw/"+digest),1048576);rawBytes+=raw.length;
            try{if(sources.size()>128||rawBytes>8388608||!digest.equals(ControllerEvidenceStore.digest(raw)))throw denied();}finally{Arrays.fill(raw,(byte)0);}
        }
        // Root verifies actual current file fingerprints; no values are emitted.
        for(String kind:List.of("read","write")){
            Path file=credentials.resolve("gitlab-"+kind+".credential");
            byte[] secret=ProtectedDeliveryRuntime.file(file,991,4096,true);
            try{if(!ControllerEvidenceStore.digest(secret).equals(kind.equals("read")?p.readCredentialSha256():p.writeCredentialSha256()))throw denied();}finally{Arrays.fill(secret,(byte)0);}
        }
        ProtectedOperatorFiles.hierarchy(target,0);
        Path evidence=target.resolve("evidence"),audit=target.resolve("audit");ProtectedOperatorFiles.hierarchy(evidence,0);ProtectedOperatorFiles.hierarchy(audit,0);
        var writes=new LinkedHashMap<Path,byte[]>();
        for(byte[] bytes:observations.values())writes.put(evidence.resolve(ControllerEvidenceStore.digest(bytes)+".json"),bytes);
        writes.put(audit.resolve(r.operationId()+".json"),notesBytes);writes.put(target.resolve(r.operationId()+".json"),permitBytes); // permit last
        for(Path path:writes.keySet())if(Files.exists(path,LinkOption.NOFOLLOW_LINKS))throw denied();
        var console=System.console();if(console==null||!("PUBLISH "+r.bodyHash()).equals(console.readLine("Type PUBLISH %s for this separately reviewed enrollment: ",r.bodyHash())))throw denied();
        validate(p,observations,notes,r,Instant.now());
        new TestProjectDeliveryPreparation(store,store,PricingContinuationCommand.profile(),Clock.systemUTC()).prepare(r);
        for(var entry:writes.entrySet())PricingContinuationCommand.exclusive(entry.getKey(),entry.getValue(),0444,0,0);
        System.out.println("PUBLISHED: exact enrollment assessment; no grant or remote write issued");
    }
    private static byte[] owned(Path root,Path path,int maximum)throws Exception{
        if(((Number)Files.getAttribute(path,"unix:uid",LinkOption.NOFOLLOW_LINKS)).longValue()!=992)throw denied();
        return ProtectedOperatorFiles.read(root,path,992,maximum,true);
    }
    private static IllegalStateException denied(){return new IllegalStateException("Pricing enrollment incomplete, stale or unreviewed");}
}
