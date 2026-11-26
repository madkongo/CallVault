# The origin id in a user block (BabApps #431)

Every `callvault.user` block carries `"origin"`: a random 12-character id made on first use and kept in the app's own preferences
(`cv_user_origin`). It is not a device identifier (no hardware, account, name or number), a reinstall or a data clear gets a new one,
and it is compared, never shown. It lets a phone tell its own block from another phone's on a shared Drive. Status: 🧪 VERIFYING.
