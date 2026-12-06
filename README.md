# QR Lens Pay

Android app jo:
1. **Multiple camera lenses** (Ultra-wide / Wide / Telephoto) ke beech ek button tap se switch karti hai.
2. **Payment QR code scan** karti hai (Google ML Kit Barcode Scanning se, poora on-device, koi internet nahi chahiye).
3. Scan hote hi agar QR ek **UPI payment QR** (`upi://pay?...`) hai, to Android ka **app chooser** khul jaata hai jisme phone me installed **koi bhi UPI app** (Google Pay, PhonePe, Paytm, BHIM, etc.) dikhti hai — user wahi se pay kar sakta hai.

## Kaise chalayein (Android Studio)

1. **Android Studio** install karein (Hedgehog ya newer): https://developer.android.com/studio
2. Is poore `QRLensPay` folder ko **"Open an existing project"** se kholein.
3. Gradle sync hone dein (pehli baar internet chahiye, dependencies download hongi).
4. Ek real Android phone (USB debugging ON) connect karein ya emulator use karein.
   - **Note:** Multiple lens switching sirf **real phone** par kaam karega jisme actual ultra-wide/telephoto cameras hon. Emulator me sirf ek hi "lens" dikhega.
5. Run (▶) dabayein.
6. App khulte hi camera permission allow karein.
7. Neeche wale button se lens switch karein, QR code ko frame ke beech me laayein.
8. UPI QR scan hote hi payment-apps ka chooser apne aap khul jaayega.

## Kaise kaam karta hai (short)

- **Lens detection:** `CameraX` + `Camera2CameraInfo` se phone ke saare back-facing cameras list kiye jaate hain, unki focal length check karke Ultra-wide / Wide / Telephoto me classify kiya jaata hai (`MainActivity.kt` → `discoverBackLenses()`).
- **QR scan:** Har camera frame `ImageAnalysis` use-case se nikal kar **ML Kit's on-device barcode scanner** ko diya jaata hai (`analyzeFrame()`).
- **Payment launch:** Jaise hi QR ka text `upi://` se start hota hai, `Intent.ACTION_VIEW` + `Intent.createChooser()` se Android khud decide karta hai konse UPI apps installed hain aur unka chooser dikhata hai — app khud kisi ek app ko hardcode nahi karti, isliye "koi bhi app" option milta hai (`openPaymentChooser()`).
- Non-UPI QR (jaise normal website link) scan ho to wo browser me khul jaata hai; aur koi random text QR ho to sirf message dikhta hai.

## Customize karna ho to

- `activity_main.xml` → colors/layout change kar sakte hain.
- `MainActivity.kt` me `resumeScanningAfterDelay()` ka 2500ms delay change kar sakte hain.
- Agar sirf specific UPI app (jaise sirf GPay) khulni ho to `openPaymentChooser()` me package name set kar ke `intent.setPackage("com.google.android.apps.nbu.paisa.user")` jaisa kuch add kar sakte hain — lekin aapki requirement (koi bhi app) ke liye current code already sahi hai.

## Zaroori permissions

- `CAMERA` — QR scan karne ke liye.
- `<queries>` (UPI scheme) — Android 11+ par installed UPI apps dekhne/launch karne ke liye zaroori hai, warna chooser khaali dikhega.
