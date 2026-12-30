# Android: sending session results to the cloud

After a session the app can send its `result.json` (counts, times, flags) and a
random device id to the results API (`shared/contracts/results.openapi.yaml`,
`POST /results`). The modern app also reads this device's own results back
(`GET /results`) for its "Past drops" page. Images and video are never sent. Sending is **off** until a
settings file with an API key has been put on the phone.

- `:core` `ResultUpload` makes the request body, `ResultSender` sends it and keeps
  what could not be sent. No Android there, so both are tested on the JVM against a
  fake server.
- `:app` `ResultUploader` runs them on a background thread and reports one status.

## Put the key on the phone

The key is never in the repo, the APK, the logs or a PR. Use one key per phone if you
can, so that a lost phone's key can be removed on its own (docs/cloud.md, "Key rotation").

1. Install the app and open it once, so that its folder exists. Then close it:

   ```bash
   adb shell am force-stop org.isabet.app
   ```

2. In a text editor, make `cloud.json` outside the repo. The address is `servers.url` in
   `results.openapi.yaml`; it must start with `https://`. Example with a fake address and key:

   ```json
   {"base_url": "https://api.example.com/v1", "api_key": "FAKE-KEY-replace-me"}
   ```

3. Copy it to the phone, open the app and delete the file on the computer:

   ```bash
   adb push cloud.json /sdcard/Android/data/org.isabet.app/files/cloud.json
   adb shell am start -n org.isabet.app/.MainActivity
   rm cloud.json
   ```

4. Check that the app took it. The log says `settings imported`, and `ls` no longer
   finds the file:

   ```bash
   adb logcat -d -s IsabetCloud
   adb shell ls /sdcard/Android/data/org.isabet.app/files/cloud.json
   ```

The app moves the settings to its private storage and deletes the pushed file. A file
that is not valid is deleted too, because it may hold a key; the old settings stay. If the
log says `settings import failed`, the pushed file is still on the phone: delete it with
`adb shell rm`. To change the key, push a new file. To turn sending off, clear the app's
data (this also makes a new device id and drops unsent results).

## The list of past results (modern app)

"My eye care" asks for the last 100 results of this device id: one attempt, no retry. The
answer is kept in `cloud/history.json` in the private storage. Any other answer, a timeout,
or a body that is no list leaves the kept one as it is, and that one shows. The server is
not asked during a session, and a request that still waits when one starts is ended. The
log gets the status code or the error's class name, never the address.

## What happens to a result

| Answer | Status | Then |
| --- | --- | --- |
| 201 | `SAVED` | done |
| 400, 413 | `REJECTED` | dropped: the same content would be refused again |
| 401, 429, 503, anything else, timeout, no network | `QUEUED` | kept, tried once at the next app start (modern app: each time its home screen opens, never during a session) |
| no valid settings | `DISABLED` | not sent, not kept |

- One attempt per result, 5 s to connect and 5 s to read.
- At most 20 results are kept; beyond that the oldest is dropped. At app start they are
  tried oldest first, stopping at the first one that has to stay.
- If a result can be neither sent nor written to storage, the status is `REJECTED` too.
- If the server stored a result but its answer was lost, the result is sent again and
  stored twice. The contract has no field to detect this.
- Certificates and host names are checked by Android as usual; there is no way to turn
  that off. Redirects are not followed.
