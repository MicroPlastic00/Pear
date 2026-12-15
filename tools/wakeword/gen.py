# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthesizes the training clips for Pear's "Hey Siri" detector with Piper.

Positives: "hey siri" in 904 LibriTTS-R speakers, three more English voices and three Polish ones
(a Polish speaker's "hej Siri"). Negatives: words that sound close, the commands said after the
wake word, everyday English and Polish sentences and word salad. Every clip is 16 kHz int16 and a
set is one .npz (clips + the speaker/voice it came from), so a held-out split can keep voices apart.

    python gen.py out/  [--scale 1.0]
"""
import argparse, os, random, sys
import numpy as np
from multiprocessing import Pool
from scipy.signal import resample_poly

# Piper voices (https://huggingface.co/rhasspy/piper-voices), each .onnx with its .onnx.json
VOICES = os.environ.get("PEARWAKE_VOICES", os.path.join(os.path.dirname(os.path.abspath(__file__)), "voices"))
LIBRI = f"{VOICES}/en_US-libritts_r-medium.onnx"
EN_OTHER = [f"{VOICES}/en_US-lessac-high.onnx", f"{VOICES}/en_US-ryan-high.onnx", f"{VOICES}/en_GB-alan-medium.onnx"]
PL = [f"{VOICES}/pl_PL-{v}-medium.onnx" for v in ("gosia", "darkman", "mc_speech")]

POS_EN = ["hey siri", "hey siri", "hey siri", "hey, siri", "hey siri.", "hey siri!", "hey siri?",
          "Hey Siri", "hey Siri,", "hey seeree"]
POS_PL = ["hej siri", "hej siri", "hej, siri", "hej siri!", "hej siri?", "hej sirii"]

CONFUSE_EN = ["hey sir", "hey sirs", "hey seri", "hey serious", "a series", "hey cherry", "hey city",
              "hey siren", "hey Sierra", "hey Syria", "hey Siena", "hey Sid", "hey Suri", "hey Shiri",
              "hey Kerry", "hey Terry", "hey sorry", "hey Siri-us", "hey there", "hey see", "hey sweetie",
              "hey sissy", "hey Cecil", "hey Ciri", "hey Kiri", "hey Rory", "hey Eerie", "hey Lori",
              "hey Siobhan", "say it clearly", "hey Sydney", "hey Sharon", "seriously", "hey Gary",
              "hey Jerry", "hey Barry", "hey Harry", "hey Mary", "hey Carrie", "hey Siri no", "hey",
              "hey hey", "hey you", "hey Google", "okay Google", "Alexa", "hey Alexa", "hey Jarvis",
              "hey Cortana", "Siri", "Siri please", "hello", "hi there", "hey buddy", "hey guys",
              "hey dude", "hey bro", "hey Cindy", "hey Sandy", "hey Steve", "hey ceiling", "theory",
              "Valerie", "salary", "celery", "cereal", "sincerely", "hey cereal", "hey celery",
              "his series", "she's here", "Cyrus", "virus", "hey Cyrus", "a theory", "hey dearie"]
CONFUSE_PL = ["hej Sara", "serio", "szary", "seria", "Syria", "hej ty", "hej", "hejka", "cześć",
              "hej siostra", "hej Sebek", "hej szefie", "hej Kiri", "hej Siwy", "siri", "hej Szymon",
              "hej Sylwia", "hej synu", "sery", "szare", "serial", "hej Gosia", "hej Iza", "hej mała",
              "hej stary", "hej skarbie", "hej sąsiedzie", "hej Basia", "hej Zosia", "hej Kasia",
              "serio serio", "hej ziomek", "się rzuca", "hej siemka", "siema", "siemano", "hej Cyryl"]
COMMANDS_EN = ["set a timer for five minutes", "set a timer for one minute", "open Instagram",
               "open Discord", "open the camera", "what time is it", "what's the weather like",
               "set an alarm for seven", "turn on the flashlight", "call mom", "play some music",
               "how are you", "tell me a joke", "open Safari", "start a stopwatch", "cancel the timer",
               "remind me to buy milk", "turn the volume up", "what day is it", "open settings"]
COMMANDS_PL = ["ustaw minutnik na pięć minut", "otwórz instagram", "otwórz discorda", "która godzina",
               "jaka jest pogoda", "ustaw budzik na siódmą", "włącz latarkę", "zadzwoń do mamy",
               "włącz muzykę", "opowiedz dowcip", "otwórz aparat", "anuluj minutnik", "jaki dziś dzień",
               "otwórz ustawienia", "przypomnij mi kupić mleko", "podgłośnij"]
SENT_EN = """I'm going to the shop later, do you need anything.
Did you see the game last night? It was crazy.
Can you pass me the charger, my phone is almost dead.
We should leave in ten minutes or we'll miss the bus.
The weather is supposed to get worse this weekend.
Honestly I have no idea what he was talking about.
Let me check my calendar and get back to you.
That movie was way better than I expected.
Turn it down a little, I'm trying to sleep.
I think the server crashed again, can you restart it.
She said the meeting was moved to Thursday afternoon.
Put the milk back in the fridge when you're done.
This level is impossible, I keep dying at the same spot.
What are we having for dinner tonight.
I'll send you the file as soon as it finishes uploading.
The train was late again so I walked home.
Do you remember where I left my keys.
We need to buy more coffee, we're almost out.
He's been playing that song on repeat all day.
Okay, so first you open the menu and then you tap settings.
Seriously, this is the third time this week.
The battery drains really fast when the screen is on.
Can you read me the next message.
I'll be there in about twenty minutes.
That's a series of really bad decisions.
His sister lives in the city near the river.
The theory is simple but the practice is hard.
Siri and Alexa are both voice assistants.
I asked her a serious question and she laughed.
Hey, could you help me carry these boxes upstairs.
Hey there, long time no see.
Hey, are you coming to the party on Saturday.
The cherry tree in the garden is blooming.
Let's meet at the station at half past six.
I can't believe how expensive everything is now.
Hold on, I'm getting another call.
The update broke my phone, it won't boot anymore.
We drove through the mountains on the way to Sierra.
They released a new season of the series yesterday.
Sorry, I didn't catch that, could you say it again.""".split("\n")
SENT_PL = """Idę do sklepu, potrzebujesz czegoś.
Widziałeś wczoraj mecz, był szalony.
Podaj mi ładowarkę, telefon zaraz mi padnie.
Musimy wyjść za dziesięć minut, bo spóźnimy się na autobus.
W weekend ma być gorsza pogoda.
Szczerze mówiąc, nie mam pojęcia o czym on mówił.
Sprawdzę kalendarz i dam ci znać.
Ten film był dużo lepszy niż myślałem.
Ścisz trochę, próbuję zasnąć.
Chyba serwer znowu padł, możesz go zrestartować.
Powiedziała, że spotkanie przesunięto na czwartek.
Odłóż mleko do lodówki jak skończysz.
Ten poziom jest niemożliwy, ciągle ginę w tym samym miejscu.
Co dzisiaj jemy na obiad.
Wyślę ci plik jak tylko się wgra.
Pociąg znowu się spóźnił, więc wróciłem pieszo.
Pamiętasz gdzie zostawiłem klucze.
Musimy kupić kawę, prawie się skończyła.
Cały dzień puszcza tę samą piosenkę.
Dobra, najpierw otwierasz menu, a potem ustawienia.
Serio, to już trzeci raz w tym tygodniu.
Bateria bardzo szybko się rozładowuje.
Hej, pomożesz mi wnieść te pudła na górę.
Hej, dawno się nie widzieliśmy.
Będę za jakieś dwadzieścia minut.
Wyszedł nowy sezon tego serialu.
Siostra mieszka w mieście nad rzeką.
Przepraszam, nie usłyszałem, możesz powtórzyć.
Zaraz, mam drugie połączenie.
Aktualizacja zepsuła mi telefon.
Ser jest w lodówce na dolnej półce.
Sara powiedziała, że przyjdzie później.
Ta gra jest serio dobra, musisz zagrać.
Szary kot siedzi na parapecie.
Mama dzwoniła, oddzwoń do niej.
Jutro rano jadę do pracy pociągiem.
Hej, gdzie jest pilot do telewizora.
Kup chleb i masło w drodze do domu.
To jest seria bardzo złych decyzji.
Siri i Alexa to asystenci głosowi.""".split("\n")


def words(path, n):
    try:
        w = [x.strip() for x in open(path, errors="ignore") if x.strip().isalpha() and len(x.strip()) < 12]
    except OSError:
        return []
    r = random.Random(len(w))
    return [" ".join(r.choice(w) for _ in range(r.randint(2, 6))) for _ in range(n)]


_voices = {}


def synth(job):
    """job = (model, speaker or None, text, seed) -> int16 16 kHz clip"""
    from piper import PiperVoice
    from piper.config import SynthesisConfig
    model, spk, text, seed = job
    if model not in _voices:
        _voices[model] = PiperVoice.load(model)
    v = _voices[model]
    r = random.Random(seed)
    cfg = SynthesisConfig(speaker_id=spk, length_scale=r.uniform(0.75, 1.35),
                          noise_scale=r.uniform(0.4, 0.9), noise_w_scale=r.uniform(0.5, 1.0))
    chunks = list(v.synthesize(text, syn_config=cfg))
    a = np.concatenate([c.audio_float_array for c in chunks]).astype(np.float64)
    sr = chunks[0].sample_rate
    g = np.gcd(sr, 16000)
    a = resample_poly(a, 16000 // g, sr // g)
    # trim the silence Piper puts around a phrase, keep 40 ms
    nz = np.flatnonzero(np.abs(a) > 0.01)
    if len(nz):
        a = a[max(0, nz[0] - 640): nz[-1] + 640]
    return (np.clip(a, -1, 1) * 32767).astype(np.int16)


def plan(kind, n, texts, rng, voices):
    jobs, tags = [], []
    for i in range(n):
        model, spk, tag = voices(rng)
        jobs.append((model, spk, rng.choice(texts), rng.randrange(1 << 30)))
        tags.append(tag)
    return jobs, tags


def libri(rng):
    s = rng.randrange(904)
    return LIBRI, s, f"libri{s}"


def en_other(rng):
    m = rng.choice(EN_OTHER)
    return m, None, os.path.basename(m)


def en_any(rng):
    return libri(rng) if rng.random() < 0.85 else en_other(rng)


def pl(rng):
    m = rng.choice(PL)
    return m, None, os.path.basename(m)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--scale", type=float, default=1.0)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    rng = random.Random(7)
    k = lambda n: max(1, int(n * a.scale))
    salad_en = words("/usr/share/dict/american-english", 400)
    salad_pl = words("/usr/share/dict/polish", 400)
    sets = {
        "pos_en": plan("pos", k(3000), POS_EN, rng, en_any),
        "pos_pl": plan("pos", k(900), POS_PL, rng, pl),
        "neg_confuse_en": plan("neg", k(2200), CONFUSE_EN, rng, en_any),
        "neg_confuse_pl": plan("neg", k(700), CONFUSE_PL, rng, pl),
        "neg_cmd": plan("neg", k(500), COMMANDS_EN, rng, en_any),
        "neg_cmd_pl": plan("neg", k(300), COMMANDS_PL, rng, pl),
        "neg_sent_en": plan("neg", k(1500), SENT_EN + salad_en, rng, en_any),
        "neg_sent_pl": plan("neg", k(900), SENT_PL + salad_pl, rng, pl),
    }
    with Pool(max(1, os.cpu_count() - 1)) as pool:
        for name, (jobs, tags) in sets.items():
            path = os.path.join(a.out, name + ".npz")
            if os.path.exists(path):
                print("have", path); continue
            clips = pool.map(synth, jobs, chunksize=8)
            lens = np.array([len(c) for c in clips])
            np.savez_compressed(path, audio=np.concatenate(clips), lens=lens, tags=np.array(tags),
                                texts=np.array([j[2] for j in jobs]))
            print(name, len(clips), "clips", round(lens.sum() / 16000 / 60, 1), "min", flush=True)


if __name__ == "__main__":
    main()
