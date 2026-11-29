package io.github.qhung13.asep.integration.internal.jira;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.TimeUnit;

/** Test peer for the controlled Jira and actual Go socket exchange. */
public final class VnT16AdmissionFixture {
    private VnT16AdmissionFixture() {}

    public static void main(String[] args) throws Exception {
        var scope = new VnT16JiraReadScope().request();
        var endpoint = URI.create("http://127.0.0.1:" + Integer.parseInt(args[2])
                + scope.uri().getRawPath() + "?" + scope.uri().getRawQuery());
        var request = HttpRequest.newBuilder(endpoint).header("Accept", "application/json")
                .header("Accept-Encoding", "identity").GET().build();
        var attempts = new VnT16JiraAttempts(Path.of(args[1]), Clock.systemUTC());
        var reader = new VnT16JiraReader(attempts,
                () -> VnT16JiraReader.get(request, "Bearer dummy-vn-t16-jira", VnT16JiraReadScope.DEADLINE));
        int code = 0;
        try {
            var authority = new VnT16WorkflowAdmission(Path.of(args[0]));
            if (args.length == 3) {
                System.out.println(authority.admit(reader).runId());
            } else {
                VnT16Investigation.run(Path.of(args[4]), authority, reader, args[3], (payload, remaining) -> {
                    var worker = new ProcessBuilder("/usr/bin/python3", "-I", "-B", "-c", """
                            import runpy, sys
                            from pathlib import Path
                            worker = runpy.run_path(sys.argv[1])
                            calls = []
                            def fixture(method, path, body=None):
                                if path == '/api/version': return {'version': '0.40.8'}
                                if path == '/api/ps': return {'models': []}
                                if path == '/api/tags':
                                    return {'models': [{'name': worker['MODEL'], 'digest': worker['DIGEST']}]}
                                assert method == 'POST' and path == '/api/generate'
                                assert 'Synthetic private summary' in body['prompt']
                                assert body['options']['num_predict'] == 1024 and body['options']['num_ctx'] == 8192
                                calls.append(path)
                                return {'model': worker['MODEL'], 'done': True, 'eval_count': 17,
                                        'prompt_eval_count': 22, 'response': '{"finding":"fixture","test_case":"fixture"}'}
                            worker['investigate'](Path(sys.argv[2]) / 'issue.txt', Path(sys.argv[3]), fixture)
                            assert calls == ['/api/generate']
                            """, args[5], payload.toString(), args[6]).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    try {
                        if (!worker.waitFor(remaining.toNanos(), TimeUnit.NANOSECONDS) || worker.exitValue() != 0) {
                            throw new IOException("isolated worker fixture failed");
                        }
                    } finally {
                        if (worker.isAlive()) worker.destroyForcibly();
                    }
                });
                System.out.println("INVESTIGATED");
            }
        } catch (IOException | RuntimeException failure) {
            code = 3;
            if (args.length == 3) attempts.retireIfStarted();
        }
        if (code != 0) System.exit(code);
    }
}
