# Source and licence of the English sounds

Generated with [Piper TTS](https://github.com/OHF-Voice/piper1-gpl) (`make audio`,
`tools/make_audio.py`) from the voice **en_US-ljspeech-high**, 1.2 times slower than
its own speed. The texts are this project's (`shared/alerts/alerts.json`, `clips.json`).

- Voice and model card:
  <https://huggingface.co/rhasspy/piper-voices/tree/main/en/en_US/ljspeech/high>
  ([MODEL_CARD](https://huggingface.co/rhasspy/piper-voices/blob/main/en/en_US/ljspeech/high/MODEL_CARD)).
- Training data: the [LJ Speech dataset](https://keithito.com/LJ-Speech-Dataset/),
  public domain. The model was trained from scratch on it, not from another voice.
- The voice's author, Bryce Beattie, gives its licence as public domain:
  <https://brycebeattie.com/files/tts/>.

So these files may be shared and changed without conditions, unlike those in `tr/`.

The two notes at the start of `aligned.wav` (also `../ding.wav`) are computed by
`tools/make_audio.py`.
