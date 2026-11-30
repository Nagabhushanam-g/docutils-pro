"""Source regression checks for the adult-targeted DocUtils Pro experience.

These checks do not verify a user's age or substitute for Google Play review.
"""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SOURCE = (ROOT / "app/src/main/java/com/docutility/pro/MainActivity.kt").read_text(encoding="utf-8")
PREFLIGHT = (ROOT / "scripts/play-release-preflight.sh").read_text(encoding="utf-8")


class AdultAudienceStartupTests(unittest.TestCase):
    def test_documents_open_without_age_selection(self):
        self.assertIn("setContent {", SOURCE)
        self.assertIn("MainScreen(", SOURCE)
        self.assertNotIn("NeutralAgeScreen", SOURCE)
        self.assertNotIn("selectedAgeTier", SOURCE)
        self.assertNotIn("AgeTier", SOURCE)

    def test_ad_consent_and_billing_restored(self):
        self.assertIn("billingManager = BillingManager(this)", SOURCE)
        self.assertIn("consentManager = AdsConsentManager(this)", SOURCE)
        self.assertIn("consentManager.refresh()", SOURCE)
        self.assertIn("showPurchaseControls = true", SOURCE)
        self.assertIn("if (isProUser || !consentManager.canRequestAds.value)", SOURCE)

    def test_ads_general_audience_rating(self):
        self.assertIn("setMaxAdContentRating(RequestConfiguration.MAX_AD_CONTENT_RATING_G)", SOURCE)
        self.assertLess(
            SOURCE.index("setMaxAdContentRating(RequestConfiguration.MAX_AD_CONTENT_RATING_G)"),
            SOURCE.index("MobileAds.initialize(this)")
        )

    def test_release_declares_adult_target_and_manual_review(self):
        status = (ROOT / "docs/FAMILIES_RELEASE_STATUS.txt").read_text(encoding="utf-8").strip()
        self.assertEqual(status, "ADULT_ONLY")
        self.assertIn("ADULT_ONLY", PREFLIGHT)
        self.assertIn("Target audience", PREFLIGHT)

    def test_empty_ad_banner_does_not_reserve_large_strip(self):
        self.assertIn("override fun onAdLoaded()", SOURCE)
        self.assertIn("override fun onAdFailedToLoad(error: LoadAdError)", SOURCE)
        self.assertIn("height(if (bannerFailed) 0.dp else 58.dp)", SOURCE)
        self.assertIn("bannerErrorCode = error.code", SOURCE)
        self.assertIn("bannerView.destroy()", SOURCE)
        self.assertIn('Text("Ad status (testing)")', SOURCE)
        self.assertIn('Text("Consent permits ad requests: "', SOURCE)

    def test_post_conversion_ad_diagnostics_and_cooldown(self):
        admanager = (ROOT / "app/src/main/java/com/docutility/pro/monetization/AdManager.kt").read_text(encoding="utf-8")
        self.assertIn("MIN_COMPLETED_ACTIONS_BETWEEN_ADS = 1", admanager)
        self.assertIn("MIN_INTERVAL_BETWEEN_ADS_MS = 120_000L", admanager)
        self.assertIn("val status: StateFlow<String>", admanager)
        self.assertIn("Interstitial request failed (code", admanager)
        self.assertIn('Text("Interstitial: " + interstitialStatus)', SOURCE)
        self.assertIn("bannerView.destroy()", SOURCE)
        self.assertNotIn("bannerView.adListener = null", SOURCE)

    def test_qa_files_remain_separate(self):
        storage = (ROOT / "app/src/main/java/com/docutility/pro/util/DocumentStorage.kt").read_text(encoding="utf-8")
        manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('"com.docutility.pro.familiesqa"', storage)
        self.assertIn('"DocUtils Families QA"', storage)
        self.assertIn('pdfRelativePath(context) + "/"', storage)
        self.assertIn('imageRelativePath(context) + "/"', storage)
        self.assertIn('manifestPlaceholders["docutilsAppLabel"] = "DocUtils Families QA"', gradle)
        self.assertIn('android:label="${docutilsAppLabel}"', manifest)


if __name__ == "__main__":
    unittest.main()
