# Turn on saving to Google Drive

Google wants every app that talks to Drive to have its own ID. It is free. You do this once, for your own build.

1. In the [Google Cloud console](https://console.cloud.google.com), create a project and turn on the **Google Drive API**.
2. Set up the consent screen (**Google Auth Platform**). Choose *External*, and add one permission: `https://www.googleapis.com/auth/drive.file`.
3. Create an OAuth client of type **iOS**, with the same bundle ID as `APP_BUNDLE_ID` in your `Config/Local.xcconfig`. There is no secret to keep.
4. Put the client ID in `Config/Local.xcconfig` and build again:

   ```
   GOOGLE_CLIENT_ID = 1234567890-abc.apps.googleusercontent.com
   ```

5. Set the publishing status to **In production**. While it says *Testing*, only the test users you list can sign in, and each sign-in ends after 7 days.

`drive.file` lets the app reach the files it makes itself and nothing else in the Drive. Google lists it as a [non-sensitive permission](https://developers.google.com/workspace/drive/api/guides/api-specific-auth), and apps that use only those [do not have to go through verification](https://support.google.com/cloud/answer/13463073).
