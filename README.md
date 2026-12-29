# PocoCam 0.1 (Poco M6 Pro 5G)

## Get the APK (free, no Android Studio)
1. Create a GitHub account and a new repository.
2. Unzip this project and upload everything in it, including the hidden `.github` folder.
   If your uploader skips it: Add file > Create new file, name it `.github/workflows/build.yml`, paste the contents.
3. Open the Actions tab, wait for "Build APK" to finish, open the run and download `PocoCam-apk`.
4. Unzip it, open `app-debug.apk` on the phone, and allow installing from that source.

If the build turns red, copy the error lines from the log and send them to Claude.
To install a newer build, uninstall the old one first (each build is signed with a new test key). Photos stay in DCIM/PocoCam.

## Limits
- 2x/5x/10x is digital: the phone has no telephoto lens or optical stabilisation.
- 50MP mode asks for the largest size the phone offers to other apps; the toast shows what was really saved.
- Portrait blur works on people only.
- AR is floating animated effects; face-following stickers are not in this version.
- 50MP photos skip looks, AR, tone mapping and digital crop.
