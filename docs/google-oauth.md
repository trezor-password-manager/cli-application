# tpm2's Google OAuth client

tpm2 signs in to Google Drive with an OAuth client of its own, built into the app
(`vault/src/jvmMain/resources/tpm2/sync/google-client.properties`). This is how it's registered.
It's done once, by the project, not by users.

## What tpm2 asks for

- **Scope:** only `https://www.googleapis.com/auth/drive.file`: tpm2 sees the files it made (the
  `tpm2` folder in My Drive), nothing else in the Drive. Google classes `drive.file` as a
  *non-sensitive* scope, so publishing the app needs Google's brand verification, but not the
  sensitive or restricted scope review (no security assessment).
- **Client type:** *Desktop app*. Signing in uses the browser, a redirect to a port on 127.0.0.1 and
  PKCE. Google doesn't treat a desktop client's secret as a secret (anyone can read it out of the
  app), so it's fine to have it in the source.

## Steps

1. **Domain.** Verify `trezor-password-manager.com` in [Google Search Console](https://search.google.com/search-console)
   with the Google account that will own the project. Google wants the consent screen's links on a
   verified domain.
2. **Pages on the website.** Google checks that they exist and are reachable (HTTPS strongly
   recommended):
   - Home page, e.g. `https://trezor-password-manager.com/`: what tpm2 is, with a link to the
     privacy policy.
   - Privacy policy, e.g. `https://trezor-password-manager.com/privacy`. It must say what tpm2 does
     with Google data. In short: tpm2 stores the user's encrypted vault files in their own Google
     Drive, in a folder it creates; it accesses only those files (`drive.file`); everything is
     encrypted on the user's computer with keys from their Trezor before upload; nothing is sent to
     the project or anyone else; the sign-in tokens stay on the user's computer; removing the
     place in tpm2 (or the app's access in the Google account settings) ends the access.
   - Optionally terms of service.
3. **Project.** In the [Google Cloud console](https://console.cloud.google.com/), create a project
   (e.g. `tpm2`) and enable the **Google Drive API**.
4. **Branding** (*Google Auth Platform → Branding*): app name `tpm2` (or the product's name),
   support email, logo (optional, but a logo means more verification), home page, privacy policy
   and terms links, authorized domain `trezor-password-manager.com`, developer contact email.
5. **Audience:** *External*. While in *Testing*, only listed test users can sign in and Google ends
   their sign-ins after 7 days.
6. **Data access:** add the scope `.../auth/drive.file`, and nothing else.
7. **Client:** *Clients → Create client → Desktop app*, name `tpm2 desktop`. Put the client ID and
   secret into `google-client.properties`:

   ```properties
   clientId=123456789-abc….apps.googleusercontent.com
   clientSecret=GOCSPX-…
   ```

8. **Publish:** *Audience → Publish app*, then submit for **brand verification**. Google may ask for
   a short screen recording of the sign-in (tpm2's Settings → Sync → F5, the consent screen, and the
   `tpm2` folder in Drive) and confirms the domain. Until it's verified users see an "unverified
   app" warning; with only non-sensitive scopes this usually takes a few business days.

## Notes

- Every build and computer must use the same client: `drive.file` shows a client only the files
  that client made, so vaults uploaded with one client are invisible to another.
- Developers can test with a client of their own without touching the built-in one:
  `TPM2_GOOGLE_CLIENT_ID` / `TPM2_GOOGLE_CLIENT_SECRET`, or `tpm2 sync add gdrive --client-id … --client-secret …`.
- Quotas: the Drive API's default quotas are per project; tpm2's requests are small (a few per
  change, one listing a minute while a vault is open), but watch the quota page as users grow.
