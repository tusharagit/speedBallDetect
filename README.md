# LiveBallSpeedApp (Real-Time 60 FPS Speed Trap)

Real-time Android camera app that locks **60 FPS**, tracks **ball-shaped moving objects**, and calculates instant ball speed (km/h & mph) across a calibrated **6–8 meter** zone on a 10m pitch using sub-frame timestamp interpolation.

## Build APK via GitHub Actions
1. Push this folder to a GitHub repository.
2. Open **Actions** -> **Build Android APK** -> download **`LiveBallSpeedApp-60fps-debug-apk`** from **Artifacts**.
3. Unzip and install `app-debug.apk`.

## How to Use on a 10m Ground
1. Place two cones/marks **6m, 7m, or 8m** apart in the middle of your 10m pitch.
2. Mount your phone **side-on (perpendicular)** to the pitch so both marks are visible on screen, and keep the phone completely steady.
3. **Drag the blue and orange dashed lines** to sit directly over your two marks.
4. Tap the matching **Zone** preset (`6m`, `7m`, `8m`, or `10m`) and your ball color (**Tennis**, **Red**, or **White**).
5. Bowl from either direction—speed flashes instantly on screen with a confirmation beep!
