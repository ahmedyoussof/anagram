# Action items: legally clean public release

Anagram is a fork of the entinyGram patchset (MIT, branding excluded)
on top of inugram and Telegram for Android (GPL-2.0-or-later).
Personal use has no obligations. Distributing the APK to anyone else
requires the items below.

## Source availability (GPL)
- [ ] Make the repository public again (or publish the matching source
      publicly for every distributed APK). Each release tag must match
      the source that built it.
- [ ] Keep LICENSE, copyright notices, and README credits to inugram
      and Telegram for Android.
- [ ] Add an explicit "Source code" link in the app About page
      pointing at this repository.

## Branding (MIT carve-out + Telegram trademark)
- [ ] Replace the entinyGram motto ("through the land and wind I
      follow you") in settings with an Anagram line, or remove it.
- [ ] Final sweep: no entinyGram or Telegram name/logo anywhere
      user-facing, nothing implying official affiliation.
- [ ] Plugin engine and catalog: the functional references that remain
      (plugin engine and catalog downloading from entinyGram repos) are
      not branding, but they make Anagram depend on their
      infrastructure. For a clean public release, either host your own
      copies or drop the plugin system.

## 3. Telegram platform rules
- [ ] Your own api_id/api_hash from my.telegram.org, replacing the
      upstream ones baked into the patch. This is required for a
      distributed third-party client.
- [x] Your own Firebase project: already done.
- [ ] Your own Maps key if maps are used, replacing the upstream key
      in the code.

## 4. If you ever go to Google Play
- [ ] Privacy policy URL, data-safety declarations, target API level
      compliance, and no deceptive-behavior flags. Ghost Mode style
      features are the main review risk there; many Telegram forks
      stay off Play for exactly this reason and distribute via
      GitHub/F-Droid instead.
- [ ] F-Droid is actually the natural home for a GPL Telegram fork,
      if you want distribution without Play's rules.

## Name
- [ ] "Anagram" is used by other companies and is close to Nagram.
      Fine for a free open-source fork; not trademarkable. Revisit
      only if commercializing.
