# DocUtils Pro — adult-targeted (18+) release decision

Owner decision: **30 November 2026**. DocUtils Pro is intended and marketed for adults **18 and over**. The prior mixed-age/Families release plan in `docs/FAMILIES_RELEASE_REVIEW.md` is superseded and is retained only as historical context.

## Application behavior

- Launch directly into the document workspace. Do not ask for or infer a birth date or show the former age-range picker.
- The free app may display ads subject to AdMob and UMP consent requirements; buying ad-free remains optional.
- The app does **not** verify the age of users. Labeling it 18+ is not technical proof that minors cannot access it.
- Continue to limit advertising to a G maximum content rating as a conservative creative safety choice.

## Google Play owner checks before release

1. Play Console → Policy → App content → Target audience and content: select **18 and over** as the **only** intended age group, provided the app, screenshots, metadata and marketing really target adults.
2. Where eligible, use **Restrict minor access** from Play Console if an actual access restriction is desired; don't claim the app enforces it internally.
3. Review the Play **content rating** questionnaire separately. The audience selection does not automatically imply that the app contains mature or explicit content.
4. Verify ads declaration, AdMob account and ad-unit settings, UMP messages, Play Billing product, privacy policy and Data safety answers.
5. Publish an accurate privacy policy and developer website and configure their public HTTPS URLs in GitHub Actions.
6. Confirm production signing certificate, Play testing, and real-device conversion quality.

The workflow marker `docs/FAMILIES_RELEASE_STATUS.txt` is `ADULT_ONLY`, recording product scope only, not release approval. Public website/privacy and production signing checks remain blocking.

Google policy:
- https://support.google.com/googleplay/android-developer/answer/9867159
- https://support.google.com/googleplay/android-developer/answer/9893335
