# Alert audio

`<lang>/<alert id lowercase>.wav`: one file per alert, named by the `audio` field
of `shared/alerts/alerts.json`. Mono, 16-bit WAV.

## Licence of the Turkish files (`tr/`)

The files in `tr/` are draft alert sounds generated with
[Piper TTS](https://github.com/OHF-Voice/piper1-gpl) (`make audio`,
`tools/make_audio.py`) from the voice **tr_TR-dfki-medium**:

- Voice and model card:
  <https://huggingface.co/rhasspy/piper-voices/tree/main/tr/tr_TR/dfki/medium>
  ([MODEL_CARD](https://huggingface.co/rhasspy/piper-voices/blob/main/tr/tr_TR/dfki/medium/MODEL_CARD))
- Training data: the **DFKI OT Data** speech database
  (<https://github.com/marytts/dfki-ot-data>), "Copyright 2009 DFKI GmbH",
  licensed under the
  [Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International License](https://creativecommons.org/licenses/by-nc-sa/4.0/)
  (CC BY-NC-SA 4.0). The model card links this licence in its dataset section.

The generated files are speech synthesised from that voice, so they follow the
same terms:

- **Attribution:** the voice tr_TR-dfki-medium, trained on DFKI OT Data,
  Copyright 2009 DFKI GmbH, CC BY-NC-SA 4.0. The sounds were generated from it
  with Piper TTS; the texts are this project's alert texts
  (`shared/alerts/alerts.json`).
- **NonCommercial:** they are for non-commercial use in this project only.
- **ShareAlike:** anyone who changes and shares them must share the result under
  CC BY-NC-SA 4.0.

This licence covers only the audio files in `tr/`, not the rest of the repository.
These are drafts: the final alerts are to be recorded with a human voice
(docs/plan.md, WP5).
