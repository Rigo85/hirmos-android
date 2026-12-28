import unittest

from release import check_order, verify_certificate, version


class DistributionTests(unittest.TestCase):
    def test_stable_version_codes(self):
        self.assertEqual(version("v0.0.1"), ("0.0.1", 1))
        self.assertEqual(version("v1.2.3"), ("1.2.3", 1_002_003))
        self.assertEqual(version("v2099.999.999")[1], 2_099_999_999)

    def test_rejects_noncanonical_or_ambiguous_versions(self):
        for tag in ("", "1.2.3", "v0.0.0", "v01.2.0", "v1.02.0", "v1.2.03", "v1.2.3-rc1",
                    "v2100.0.0", "v0.1000.0", "v1.0.1000", "v1.2.3\n", "v1.2.3/extra"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                version(tag)

    def test_order_is_numeric(self):
        check_order("v1.10.0", ["v1.9.999", "v1.10.0", "v-next"])
        with self.assertRaises(ValueError):
            check_order("v1.9.999", ["v1.10.0"])

    def test_pins_exactly_one_distribution_signer(self):
        fingerprint = "ab" * 32
        signer = f"Number of signers: 1\nV3.0 Signer: certificate SHA-256 digest: {fingerprint}\n"
        verify_certificate(signer, ":".join(["AB"] * 32))
        verify_certificate(signer.replace("V3.0 Signer:", "Signer #1"), fingerprint)
        for info in ("", signer * 2, signer.replace("signers: 1", "signers: 2"),
                     "CN=Android Debug\n" + signer, signer.replace("ab", "cd")):
            with self.subTest(info=info), self.assertRaises(ValueError):
                verify_certificate(info, fingerprint)


if __name__ == "__main__":
    unittest.main()
