X1 TV - ADTH USB FORK (With The Help of Google Search AI)

Prototype Over-the-air TV app for the Adth Usb Tuner (ATSC 1.0 and Unencrypted ATSC 3.0).
It uses the Adth USB built-in tuner and plays the broadcast with the box's
own decoders. No codecs and no DRM are included: protected ATSC 3.0 services will probably never work on the USB but can work on the adth box (source code needs to be modified).

Fork of Original Source Code made possible by djrtechnologies (better known as WNY Over The Air Youtube Channel).

For more information about the original project, visit https://djrtechnologies.net/app/x1tv

Build (Android SDK 34, NDK, JDK; no Gradle):

  ./build-app.sh (This works)
  
  ./test-app.sh (Borked currently)

License: GPL-2.0-only. HDTVMate/ is a userspace port of the cxd28xx driver
(github.com/koreapyj/cxd28xx, GPL-2.0-only) at the commit in HDTVMate/UPSTREAM_COMMIT.

## AI Assistance Disclosure

Portions of this fork—including the ADTH SL3000 JNI integration, USB bridge handling, ATSC 3.0 ALP-to-TS stream parsing, and build script updates—were developed with assistance from AI tools (Google AI). All AI-assisted code was tested and verified on actual ADTH USB tuner hardware.

![Static Badge](https://img.shields.io/badge/ai_disclosure_type-ai_assisted-purple)
