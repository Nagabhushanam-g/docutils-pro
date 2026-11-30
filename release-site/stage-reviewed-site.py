#!/usr/bin/env python3
"""Stage a reviewed DocUtils Pro privacy page locally before Firebase Hosting deployment.

No publication takes place. The publisher must review and explicitly approve
both the privacy disclosures and Play Console Data safety answers first.
"""
from pathlib import Path
import argparse
import re

ROOT = Path(__file__).resolve().parent
REVIEW = ROOT / "privacy.review.html"
PUBLIC = ROOT / "public"
POLICY = PUBLIC / "privacy.html"
HOME = PUBLIC / "index.html"


def stage(approve: bool):
    if not approve:
        raise ValueError("Publisher approval required: use --approve-reviewed-policy only after reviewing disclosures and Play Data safety.")
    if POLICY.exists():
        raise ValueError("A staged privacy.html already exists; refusing to overwrite it.")
    review = REVIEW.read_text(encoding="utf-8")
    for required in ("Nagabhushana Guntreddi", "bhushanam2nag@gmail.com", "adults aged 18"):
        if required.lower() not in review.lower():
            raise ValueError("Privacy review page does not contain confirmed publisher, contact and audience: " + required)
    if re.search(r"\\[INSERT|\\[PUBLISH|DRAFT — DO NOT PUBLISH", review, flags=re.I):
        raise ValueError("Privacy review page contains unfinished draft markers.")
    policy = review.replace("Privacy Policy (Review Copy)", "Privacy Policy").replace(
        "Proposed effective date:", "Effective date:"
    )
    homepage = HOME.read_text(encoding="utf-8")
    old = "The reviewed privacy policy will be published here before the public release."
    if old not in homepage:
        raise ValueError("Homepage privacy placeholder is missing; review the site manually.")
    homepage = homepage.replace(old, '<a href="/privacy.html">Privacy policy</a>.')
    POLICY.write_text(policy, encoding="utf-8")
    HOME.write_text(homepage, encoding="utf-8")
    print("Prepared local public/privacy.html and linked it from the homepage.")
    print("Nothing has been deployed. Review the staged pages and then run:")
    print('  cd release-site')
    print('  firebase deploy --only hosting --project YOUR_FIREBASE_PROJECT_ID')
    print("After deployment, verify /privacy.html and /app-ads.txt over HTTPS.")


def main():
    parser = argparse.ArgumentParser(description="Prepare approved Firebase Hosting files locally without deployment.")
    parser.add_argument("--approve-reviewed-policy", action="store_true", help="Publisher has reviewed all privacy disclosures and Play Data safety information.")
    args = parser.parse_args()
    try:
        stage(args.approve_reviewed_policy)
    except (ValueError, OSError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
