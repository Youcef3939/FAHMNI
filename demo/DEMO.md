# Fahimni demo (5 minutes)

## Before the demo (morning, backend laptop + phone on USB)

1. Start the backend: `cd backend && ..\.venv\Scripts\python -m uvicorn app.main:app --host 127.0.0.1 --port 8000`
2. `adb reverse tcp:8000 tcp:8000`
3. `python demo/make_papers.py`, then print the four sheets or show them full screen.
4. `.venv\Scripts\python demo\warm_cache.py` must end with every line `warm`.
5. Install the app. To show the one-time consent again: `adb shell pm clear com.example.fahimni`
   (this also deletes the saved papers and the permissions).
6. Phone: media volume up, "do not disturb" on, screen timeout long, an offline Arabic voice installed
   (Settings > Text-to-speech > Arabic). The offline part needs it.
7. Do one full rehearsal after warming: the answers the app builds itself are cached by it.

## Script

| Time | Do | Expected |
|---|---|---|
| 0:00 | Say what it is (see "What we claim"). | |
| 0:30 | Open the app. Point at **1 STEG**. | Welcome, guidance, automatic capture. |
| 1:00 | First time only: **volume up** to consent. | "Numbers hidden", then amount, deadline, where to pay. |
| 1:40 | Say أيه to save, then أيه to the reminder. | Saved, encrypted on the phone. |
| 2:00 | Ask قدّاش؟ then وين نخلّص؟ | Short spoken answers. |
| 2:30 | Say ورقة جديدة. Point at **3 Topnet**. Say لا to save. | Answer ends with "not from an official source". |
| 2:45 | Say ورقة جديدة. Point at **4 Caisse d'assurance maladie** (fictitious). Say لا to save. | See "Paper 4" below: it says what is written on the paper. |
| 3:15 | Offline: `adb reverse --remove tcp:8000`. Say ورقة جديدة, point at **2 SONEDE**. | Offline tone, read on the phone with a warning. |
| 3:50 | Say أيه to save. | Saved, waits for the connection. |
| 4:10 | `adb reverse tcp:8000 tcp:8000`, then say ورقة جديدة and lower the phone. | Within about 10 s the waiting paper is read aloud. |
| 4:40 | Say أوراقي. | The list of saved papers. |

Paper 4, a sender with no sourced procedure. Expected answer (the paper type's name may differ):

> هاذي ورقة من الضمان الاجتماعي. المبلغ 120 دينار. آخر أجل 15 جانفي 2027. الورقة تقول: تنجّم تخلّص في الشبّاك
> ولا على الإنترنت. وإذا تأخّرت، يزيدو في المبلغ. هاذا من الورقة، موش من مصدر رسمي.

No sender is named: the model calls this fund "CNAM", which is not printed on the paper, so it is dropped.
Asking وين نخلّص؟ here repeats the "الورقة تقول" sentence.

Volume keys answer every question (up = yes, down = no) if the room is too loud for voice.

## Airplane mode

Airplane mode alone does **not** cut the backend: `adb reverse` goes through the USB cable.
To test offline for real: turn airplane mode on **and** run `adb reverse --remove tcp:8000`.
Expected: offline tone and banner, the paper is read on the phone, nothing is sent.

## What we claim (nothing more)

- Card, bank and ID numbers are hidden **on the phone** before the photo is uploaded.
- The AI service still reads the rest of the paper.
- Consent is asked before the first upload. Papers are saved only on a yes, encrypted (AES-256).
- Medical and identity papers are not explained and not saved.
- Payment steps are fixed text; only STEG's come from the company's own site.
- For other senders the app says what the paper itself states (where to pay, penalty or cut if late), only
  after finding it in the text read from the paper, and says it is not an official source.
- No comparison with other models has been measured.

## If something fails

- No sound from the backend voice: the phone's own voice takes over. Keep going.
- Which voice answered: the backend window prints `tts answered provider=... cached=...`.
- Backup recording: use the phone's **own screen recorder with media sound on**.
  `adb shell screenrecord` records no sound.
