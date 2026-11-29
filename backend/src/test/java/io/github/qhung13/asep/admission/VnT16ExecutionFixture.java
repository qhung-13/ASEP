package io.github.qhung13.asep.admission;

import io.github.qhung13.asep.integration.VnT16ExecutionInput;
import io.github.qhung13.asep.integration.internal.jira.VnT16ExecutionInputTestSupport;

import io.github.qhung13.asep.codedelivery.IsolatedPricingVerifier;
import io.github.qhung13.asep.codedelivery.VnT16PricingController;
import io.github.qhung13.asep.codedelivery.VnT16PricingTestSupport;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** Actual Java/Go/Python/oracle contracts with clearly synthetic controlled input.
 * No token, credential mount, live issuer, real inference or remote request. */
public final class VnT16ExecutionFixture {
    public static void main(String[] args)throws Exception{
        if(args.length!=8 && (args.length!=9 || !Files.isRegularFile(Path.of("/.dockerenv"))))throw new IllegalArgumentException();
        var json=JsonMapper.builder().build();
        Path scratch=Path.of(args[1]),runtime=Path.of(args[2]),repo=Path.of(args[3]);
        Path base=Files.createDirectory(scratch.resolve("base")),evidence=Files.createDirectory(scratch.resolve("evidence"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var objects=json.readTree(Files.readAllBytes(repo.resolve("backend/src/test/resources/acceptance/vn-t16/base-objects.json")));
        for(String key:List.of("base.commit","base.tree","src.tree","pricing.js")){
            Files.write(base.resolve(key),Base64.getDecoder().decode(objects.path(key).asString()));
            Files.setPosixFilePermissions(base.resolve(key),PosixFilePermissions.fromString("r--r--r--"));
        }
        Path oracle=scratch.resolve("pricing-oracle.mjs");
        Files.copy(repo.resolve("backend/src/test/resources/acceptance/vn-t16/pricing-oracle.mjs"),oracle);
        Files.setPosixFilePermissions(oracle,PosixFilePermissions.fromString("r--r--r--"));
        var controller=args.length==9
                ?VnT16PricingTestSupport.controller(base,evidence,Path.of(args[4]),Path.of(args[8]),0)
                :VnT16PricingTestSupport.controller(base,evidence,Path.of(args[4]),oracle);
        controller.baseline();
        VnT16ExecutionInput.Input input=VnT16ExecutionInputTestSupport.input(runtime,scratch,URI.create(args[5]),args[7]);
        boolean failTests=args[6].equals("failed-tests");
        try {
        VnT16LocalExecution.run(input,request->VnT16ExecutionInput.exchange(Path.of(args[0]),request),(stage,payload,remaining)->{
            String program="import runpy,json,sys; from pathlib import Path; m=runpy.run_path(sys.argv[1]); stage=sys.argv[2]; payload=Path(sys.argv[3]); source=Path(sys.argv[4]); "
                +"fields={'investigation':('finding','test_case'),'planning':('path','change','test'),'implementation':('expression',)}[stage]; "
                +"prompt=m['isolated_prompt'](payload/'issue.txt',source,stage,None if stage=='investigation' else payload/'workspace/prior.json'); "
                +"proposals={'investigation':{'finding':'Synthetic percentage defect in src/pricing.js','test_case':'percentage'},'planning':{'path':'src/pricing.js','change':'percentage divisor','test':'independent oracle'},'implementation':{'expression':'price - price * discountPercent / 100'}}; "
                +"query=lambda *a,**k: {'done':True,'model':m['MODEL'],'eval_count':32,'prompt_eval_count':128,'response':json.dumps(proposals[stage])}; "
                +"proposal,tokens=m['generate_proposal'](prompt,fields,query); print(json.dumps({'proposal':proposal,'outputTokens':tokens,'modelDigest':m['DIGEST'],'runtimeVersion':'0.40.8','model':m['MODEL']}))";
            var result=IsolatedPricingVerifier.command(List.of("/usr/bin/python3","-I","-B","-c",program,repo.resolve("agent-runtime/asep_agent/vn_t16_investigate.py").toString(),stage,payload.toString(),base.resolve("pricing.js").toString()),remaining,8192);
            if(result.exitCode()!=0)throw new IllegalStateException("controlled Python boundary failed");
            var response=VnT16ExecutionInput.parse(result.output());
            if(failTests&&stage.equals("implementation"))((tools.jackson.databind.node.ObjectNode)response.path("proposal")).put("expression","price - price * discountPercent / 10");
            return response;
        },(run,attempt,task,version,fingerprint,expression,usage)->{
            var result=controller.sealAndVerify(run,attempt,task,version,fingerprint,expression,
                    args[7].equals("FIXTURE-48")?VnT16PricingController.MVP_POLICY:"vn-t16-local-v1");controller.recordUsage(run,usage);return result;
        });
        if(failTests)throw new AssertionError("incorrect candidate passed");
        }catch(java.io.IOException expected){if(!failTests)throw expected;}
        if(Files.exists(runtime.resolve("jira-payload")))throw new IllegalStateException("text retained");
        System.out.println((failTests?"BLOCKED SYNTHETIC:":"VERIFIED SYNTHETIC:")+" controlled Jira -> Java -> Go reservations -> isolated Python -> trusted seal -> independent Node oracle -> Go "+(failTests?"FAILED":"REVIEWING")+"; text cleaned");
    }
}
