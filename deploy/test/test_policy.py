import unittest

from deploy.policy import check_compose, check_scan


class ComposePolicyTest(unittest.TestCase):
    def setUp(self):
        self.bot = {
            "image": "candidate", "user": "10001:10001", "pull_policy": "never",
            "read_only": True, "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"],
        }

    def test_only_the_local_candidate_is_accepted(self):
        check_compose({"services": {"bot": self.bot}}, "candidate")
        for change in ({"image": "another"}, {"build": "."}, {"pull_policy": "always"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                check_compose({"services": {"bot": self.bot | change}}, "candidate")

    def test_root_or_added_privileges_block_the_release(self):
        for change in ({"user": "0:10001"}, {"user": "root"}, {"user": ""}, {"privileged": True},
                       {"cap_add": ["SYS_ADMIN"]}, {"security_opt": []}, {"cap_drop": []}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                check_compose({"services": {"bot": self.bot | change}}, "candidate")


class ScanPolicyTest(unittest.TestCase):
    def setUp(self):
        self.os = {"Class": "os-pkgs", "Packages": [{"Name": "libc6"}]}
        self.jar = {"Class": "lang-pkgs", "Type": "jar", "Packages": [{
            "Name": "org.springframework.boot:spring-boot",
            "FilePath": "opt/assistant/app.jar/BOOT-INF/lib/spring-boot-3.5.15.jar",
        }]}
        self.metadata = {"RepoTags": ["candidate"], "ImageConfig": {"config": {"User": "10001:10001"}}}
        self.report = {"Metadata": self.metadata, "Results": [self.os, self.jar]}

    def test_scanner_must_see_expected_image_and_user(self):
        with self.assertRaises(ValueError):
            check_scan(self.report, "another")
        self.metadata["ImageConfig"]["config"]["User"] = "0"
        with self.assertRaises(ValueError):
            check_scan(self.report, "candidate")

    def test_requires_both_os_and_nested_java_libraries(self):
        self.assertEqual((1, 1), check_scan(self.report, "candidate"))
        for results in ([], [self.os], [self.jar], [self.os, self.jar | {"Packages": []}]):
            with self.subTest(results=results), self.assertRaises(ValueError):
                check_scan(self.report | {"Results": results}, "candidate")
        self.jar["Packages"][0]["FilePath"] = "opt/assistant/app.jar"
        with self.assertRaises(ValueError):
            check_scan(self.report, "candidate")

    def test_blocks_critical_even_without_a_fix_and_high_with_a_fix(self):
        for result in self.report["Results"]:
            for severity, fix in (("CRITICAL", ""), ("CRITICAL", "2"), ("HIGH", "2")):
                with self.subTest(severity=severity, fix=fix), self.assertRaisesRegex(ValueError, "test-issue"):
                    result["Vulnerabilities"] = [{
                        "VulnerabilityID": "test-issue", "PkgName": "example", "InstalledVersion": "1",
                        "Severity": severity, "FixedVersion": fix,
                    }]
                    check_scan(self.report, "candidate")
            del result["Vulnerabilities"]

    def test_does_not_block_high_without_a_fix_or_medium(self):
        self.os["Vulnerabilities"] = [{"Severity": "HIGH"}]
        self.jar["Vulnerabilities"] = [{"Severity": "MEDIUM", "FixedVersion": "2"}]
        check_scan(self.report, "candidate")
