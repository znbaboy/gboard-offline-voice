# Changelog

## 3.0.1

Changes since 2.19.0:

- **Rewritten from scratch** for Gboard 18.8.4.1022711984-release-arm64-v8a
- **Use the APK bundle, not the plain APK:** patch the 18.8.4 bundle that includes `split_dictation_feature_split.apk`. Google's dictation library is in there and isn't included here. Patching needs internet
- **Now two patches:** Offline advanced voice typing, and Remove network access
- **New layout in Voice typing settings:** Advanced voice typing, Microphone and Troubleshooting
- **Incognito:** voice typing has its own switch again. If the mic is missing in incognito, turn the switch off and on once
- **Removed:** the setup screen and the Punctuation from Speech Services switch

## 2.19.0

Changes since 2.11.1:

- **Fewer setup steps:** Google's punctuation and emoji files are now added while patching, so the in-app download step is gone. Patching needs internet
- **New switch:** Punctuation from Speech Services (Voice typing settings, off by default). Off uses Gboard's own punctuation
- **Learning from corrections:** turned on Gboard's own on-device feature. Off in incognito
- **Turned on Gboard's own fixes:** cleaner spacing around punctuation, faster word suggestions, fewer language checks
- **Removed:** GIF search and Gboard's internet permission
- **Removed:** the wait for the last words when you stop the mic. Pause before stopping so they aren't cut off
- **Incognito:** voice typing is always allowed, no switch
- **Setup screen:** fixed the English (US) download status
