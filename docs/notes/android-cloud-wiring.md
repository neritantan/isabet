# Android: the cloud client is connected

`ResultUploader` (PR #60, [android-cloud-client.md](android-cloud-client.md)) now runs in
`MainActivity`:

- `onCreate`: `ResultUploader.start()` imports a pushed `cloud.json`, makes the device id
  and retries kept results once.
- Each session records its `started_at` when it starts.
- At `RESULT`, after the result screen is posted, `send()` runs in the background. Its
  outcome is one line under the result:

  | Status | Line on the result screen |
  | --- | --- |
  | no answer yet, or `DISABLED` (no key) | nothing: the screen is as before |
  | `SAVED` | Sonuç buluta kaydedildi. |
  | `QUEUED` | Sonuç şu an gönderilemedi. Telefonda saklandı; uygulama bir sonraki açılışta yeniden gönderecek. |
  | `REJECTED` | Sonuç buluta gönderilemedi ve yeniden denenmeyecek. |

- The log (tag `IsabetRun`) has `upload <STATUS> started_at=<ISO time> at=<ISO time>`, to
  find the record on the server. The device id and the key are never logged.
- `models`: `tip_detector` `uc_box25_nomos`, `bottle_detector` `sise_real640_640x384`
  (the default) or `sise_real640` (`--es sise 640`), from `ResultUpload.androidModels`.
- `rules_version` is rules.json's. The app runs with demo.json over it (close_eye 10 s,
  aim 8 mm), and `rules_version` does not show that.

## Notes for Sadık

- README.md (lines 59-60 and step 4 of the plan list) still says the app sends nothing
  to the cloud. That is no longer true once this is merged. I did not edit the README
  because you wrote it.
- `rules_version` cannot tell a demo run from a normal one. If the records need that, it
  is a contract change.
