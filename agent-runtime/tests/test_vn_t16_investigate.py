import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from asep_agent import vn_t16_investigate as supervisor


class SupervisorTest(unittest.TestCase):
    def test_waits_for_previous_model_unload_without_generating(self):
        answers, calls = [["loaded"], ["loaded"], []], []

        def query(method, path, payload=None):
            calls.append((method, path))
            return {"models": answers.pop(0)}

        with patch.object(supervisor.time, "sleep"):
            supervisor.await_model_unloaded(query)
        self.assertEqual(calls, [("GET", "/api/ps")] * 3)

    def test_wait_is_bounded_and_precheck_still_rejects_loaded_model(self):
        source = Path(__file__)
        query = lambda method, path, payload=None: {
            "/api/version": {"version": "0.40.8"},
            "/api/tags": {"models": [{"name": supervisor.MODEL, "digest": supervisor.DIGEST}]},
            "/api/ps": {"models": ["loaded"]}}[path]
        supervisor.await_model_unloaded(query, seconds=0)
        digest = supervisor.hashlib.sha256(source.read_bytes()).hexdigest()
        with patch.object(supervisor, "SOURCE_SHA", digest), self.assertRaises(ValueError):
            supervisor.precheck(source, query)

    def test_non_ascii_proposal_stays_within_java_output_bound(self):
        proposal = {"finding": "\u1ec7" * 1200, "test_case": "\u0111" * 1200}
        encoded = supervisor.encode_stage(proposal, 1024)
        self.assertLessEqual(len(encoded), 8192)
        self.assertEqual(json.loads(encoded)["proposal"], proposal)


if __name__ == "__main__":
    unittest.main()
