import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from publish import validate_source, validate_scan, registry_ref, PublishError


class PublishTests(unittest.TestCase):
    def test_existing_image_must_belong_to_exact_source_revision(self):
        config = {'config': {'Labels': {'org.opencontainers.image.revision': 'a' * 40,
                                        'org.opencontainers.image.source': 'https://github.com/HappyGladDelightedJoy/bitcomputer-emr'}}}
        validate_source(config, 'a' * 40, 'HappyGladDelightedJoy/bitcomputer-emr')
        for sha, repo in [('b' * 40, 'HappyGladDelightedJoy/bitcomputer-emr'), ('a' * 40, 'another/repo')]:
            with self.assertRaises(PublishError):
                validate_source(config, sha, repo)

    def test_scan_uses_same_fixable_critical_gate_as_aws(self):
        validate_scan({'Results': [{'Vulnerabilities': [{'Severity': 'HIGH', 'FixedVersion': '1'}, {'Severity': 'CRITICAL'}]}]})
        with self.assertRaises(PublishError):
            validate_scan({'Results': [{'Vulnerabilities': [{'Severity': 'CRITICAL', 'FixedVersion': '1'}]}]})
        with self.assertRaises(PublishError):
            validate_scan({})

    def test_only_two_services_and_full_sha_are_published(self):
        ref = registry_ref('asia-northeast3-docker.pkg.dev/emr-example/emr-images', 'frontend', 'a' * 40)
        self.assertTrue(ref.endswith(':sha-' + 'a' * 40))
        for image, sha in [('ai', 'a' * 40), ('spring-boot', 'a' * 7), ('frontend', 'main;bad')]:
            with self.assertRaises(PublishError):
                registry_ref('asia-northeast3-docker.pkg.dev/emr-example/emr-images', image, sha)


if __name__ == '__main__':
    unittest.main()
