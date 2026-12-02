// Atlas · voz. Convierte texto a voz con ElevenLabs o Google Cloud Text-to-Speech (el que tenga llave).
// Secretos: ELEVENLABS_API_KEY y/o GOOGLE_TTS_API_KEY, y ATLAS_APP_TOKEN (encabezado x-atlas-token).
// POST {text, voice?, rate?}  -> audio/mpeg
// POST {op:"voices"}          -> {voices:[{name, languageCode, tier}]} solo masculinas
// Las voces de ElevenLabs se nombran "el-XX-Nombre" para que la app las trate igual que las de Google.

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'content-type, x-atlas-token',
  'Access-Control-Allow-Methods': 'POST, OPTIONS',
};
const DEFAULT_GOOGLE = 'es-US-Neural2-B';
const EL_MODEL = 'eleven_multilingual_v2';
const MAX_CHARS = 1500;

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { ...CORS, 'Content-Type': 'application/json' } });
}
function safeEqual(a: string, b: string) {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}
const tierOf = (n: string) => n.includes('Chirp3-HD') ? 'chirp3-hd' : n.includes('Chirp') ? 'chirp' : n.includes('Studio') ? 'studio' : n.includes('Neural2') ? 'neural2' : n.includes('Wavenet') ? 'wavenet' : n.includes('Polyglot') ? 'polyglot' : 'standard';
const TIER_ORDER = ['chirp3-hd', 'studio', 'neural2', 'chirp', 'wavenet', 'polyglot', 'standard'];

// ---------- ElevenLabs ----------
type ElVoice = { id: string; name: string; label: string };
let elCache: { at: number; list: ElVoice[] } | null = null;

const slug = (s: string) => s.normalize('NFD').replace(/\p{Mn}+/gu, '').replace(/[^A-Za-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 40) || 'Voz';

// Voces masculinas de fábrica de ElevenLabs (hablan español con eleven_multilingual_v2).
const EL_PREMADE_MALE: ElVoice[] = [
  // George va primero: es la voz por defecto de Atlas (decisión del señor).
  ['JBFqnCBsd6RMkjVDRZzb', 'George'], ['nPczCjzI2devNBz1zQrb', 'Brian'], ['pNInz6obpgDQGcFmaJgB', 'Adam'],
  ['onwK4e9ZLuTAKqWW03F9', 'Daniel'], ['pqHfZKP75CvOlQylNhV4', 'Bill'], ['CwhRBWXzGAHq8TQ4Fs17', 'Roger'],
  ['N2lVS1w4EtoT3dr4eOWO', 'Callum'], ['iP95p4xoKVk53GoZ742B', 'Chris'], ['cjVigY5qzO86Huf0OWal', 'Eric'],
  ['TX3LPaxmHKxFdv7VOQHJ', 'Liam'], ['bIHbv24MWmeRgasZH58o', 'Will'], ['IKne3meq5aSn9XLyUdCD', 'Charlie'],
  ['VR6AewLTigWG4xSOukaG', 'Arnold'], ['2EiwWnXFnvU5JabPnv8n', 'Clyde'], ['ErXwobaYiN019PkySvjV', 'Antoni'],
  ['TxGEqnHWrfWFTfGW9XjX', 'Josh'], ['yoZ06aMxZJJ28mfd3POQ', 'Sam'], ['CYw3kZ02Hs0563khs1Fj', 'Dave'],
  ['D38z5RcWu1voky8WS1ja', 'Fin'], ['29vD33N1CtxCmqQRPOHJ', 'Drew'], ['5Q0t7uMcjvnagumLfvZi', 'Paul'],
  ['GBv7mTt0atIp3Br8iCZE', 'Thomas'], ['ODq5zmih8GrVes37Dizd', 'Patrick'], ['SOYHLrjzK2X1ezoPC6cr', 'Harry'],
  ['flq6f7yk4E4fJM5XTYuZ', 'Michael'], ['g5CIjZEefAph4nQFvHAz', 'Ethan'], ['ZQe5CZNOzWyzPSCn5a3c', 'James'],
  ['Zlb1dXrM653N07WRdFW3', 'Joseph'], ['bVMeCyTHy58xNoL34h3p', 'Jeremy'],
].map(([id, label]) => ({ id, name: `el-ES-${label}`, label }));

async function elVoices(key: string): Promise<ElVoice[]> {
  if (elCache && Date.now() - elCache.at < 10 * 60_000) return elCache.list;
  const r = await fetch('https://api.elevenlabs.io/v1/voices', { headers: { 'xi-api-key': key } });
  // Una llave limitada solo a "Texto a voz" no puede leer la lista: usar las voces masculinas de fábrica.
  if (r.status === 401 || r.status === 403) {
    elCache = { at: Date.now(), list: EL_PREMADE_MALE };
    return EL_PREMADE_MALE;
  }
  if (!r.ok) throw new Error(`ElevenLabs ${r.status}`);
  const j = await r.json();
  type Raw = { voice_id: string; name: string; labels?: Record<string, string>; category?: string };
  const raw: Raw[] = j.voices ?? [];
  const male = raw.filter((v) => (v.labels?.gender ?? '').toLowerCase() === 'male');
  // Primero las que dicen español/mexicano, luego las clonadas o de la biblioteca, luego las de fábrica.
  const score = (v: Raw) => {
    const t = JSON.stringify(v.labels ?? {}).toLowerCase() + ' ' + v.name.toLowerCase();
    return (/(mexic|latin|spanish|español|espanol|\bes\b)/.test(t) ? 0 : 2) + (v.category === 'premade' ? 1 : 0);
  };
  male.sort((a, b) => (a.name.startsWith('George') ? -1 : 0) - (b.name.startsWith('George') ? -1 : 0) || score(a) - score(b) || a.name.localeCompare(b.name));
  const used = new Set<string>();
  const list = male.map((v) => {
    let label = slug(v.name.split(' - ')[0]);
    while (used.has(label)) label += '-2';
    used.add(label);
    const mx = /(mexic|latin)/.test(JSON.stringify(v.labels ?? {}).toLowerCase());
    return { id: v.voice_id, name: `el-${mx ? 'MX' : 'ES'}-${label}`, label };
  });
  elCache = { at: Date.now(), list };
  return list;
}

async function elSpeak(key: string, voice: string, text: string, rate: number): Promise<Response> {
  const list = await elVoices(key);
  const v = list.find((x) => x.name === voice) ?? list[0];
  if (!v) return json({ error: 'Su cuenta de ElevenLabs no tiene voces masculinas. Agregue una desde la Biblioteca de voces.' }, 502);
  const r = await fetch(`https://api.elevenlabs.io/v1/text-to-speech/${v.id}?output_format=mp3_44100_128`, {
    method: 'POST',
    headers: { 'xi-api-key': key, 'content-type': 'application/json', accept: 'audio/mpeg' },
    body: JSON.stringify({
      text,
      model_id: EL_MODEL,
      voice_settings: { stability: 0.45, similarity_boost: 0.8, style: 0.35, use_speaker_boost: true, speed: Math.min(1.2, Math.max(0.8, rate)) },
    }),
  });
  if (!r.ok) {
    const detail = (await r.text()).slice(0, 300);
    console.error('elevenlabs tts', r.status, detail);
    const msg = r.status === 401 ? 'La llave de ElevenLabs no es válida' : /quota/i.test(detail) ? 'Se acabaron los caracteres del mes en ElevenLabs' : 'ElevenLabs no pudo generar la voz';
    return json({ error: msg, status: r.status }, 502);
  }
  return new Response(await r.arrayBuffer(), { headers: { ...CORS, 'Content-Type': 'audio/mpeg', 'Cache-Control': 'no-store' } });
}

// ---------- Google ----------
async function googleVoices(key: string) {
  const out: { name: string; languageCode: string; tier: string }[] = [];
  for (const lang of ['es-US', 'es-ES']) {
    const r = await fetch(`https://texttospeech.googleapis.com/v1/voices?languageCode=${lang}&key=${encodeURIComponent(key)}`);
    if (!r.ok) throw new Error(`Google ${r.status}`);
    const j = await r.json();
    for (const v of j.voices ?? []) {
      if (v.ssmlGender === 'MALE' && (v.languageCodes ?? []).some((c: string) => c.startsWith('es-'))) {
        out.push({ name: v.name, languageCode: v.languageCodes[0], tier: tierOf(v.name) });
      }
    }
  }
  out.sort((a, b) => (a.languageCode === 'es-US' ? 0 : 1) - (b.languageCode === 'es-US' ? 0 : 1) || TIER_ORDER.indexOf(a.tier) - TIER_ORDER.indexOf(b.tier) || a.name.localeCompare(b.name));
  return out;
}

async function googleSpeak(key: string, voice: string, text: string, rate: number): Promise<Response> {
  const name = /^[a-z]{2}-[A-Z]{2}-[A-Za-z0-9-]+$/.test(voice) && !voice.startsWith('el-') ? voice : DEFAULT_GOOGLE;
  const audioConfig: Record<string, unknown> = { audioEncoding: 'MP3', speakingRate: Math.min(1.4, Math.max(0.8, rate)) };
  if (!name.includes('Chirp')) audioConfig.pitch = -2.0; // un poco más grave en voces que lo permiten
  const r = await fetch(`https://texttospeech.googleapis.com/v1/text:synthesize?key=${encodeURIComponent(key)}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ input: { text }, voice: { languageCode: name.slice(0, 5), name }, audioConfig }),
  });
  if (!r.ok) {
    console.error('google tts', r.status, (await r.text()).slice(0, 300));
    return json({ error: 'Google no pudo generar la voz', status: r.status }, 502);
  }
  const j = await r.json();
  const bin = Uint8Array.from(atob(j.audioContent ?? ''), (c) => c.charCodeAt(0));
  return new Response(bin, { headers: { ...CORS, 'Content-Type': 'audio/mpeg', 'Cache-Control': 'no-store' } });
}

Deno.serve(async (req) => {
  if (req.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
  if (req.method !== 'POST') return json({ error: 'Método no permitido' }, 405);
  const expected = Deno.env.get('ATLAS_APP_TOKEN') ?? '';
  if (!expected || !safeEqual(req.headers.get('x-atlas-token') ?? '', expected)) return json({ error: 'No autorizado' }, 401);
  const elKey = (Deno.env.get('ELEVENLABS_API_KEY') ?? '').trim();
  const gKey = (Deno.env.get('GOOGLE_TTS_API_KEY') ?? '').trim();
  if (!elKey && !gKey) {
    // Diagnóstico: nombres de secretos parecidos (nunca valores), por si quedó con otro nombre.
    const near = Object.keys(Deno.env.toObject()).filter((n) => /ELEVEN|LABS|TTS|VOZ|VOICE/i.test(n)).map((n) => JSON.stringify(n));
    console.log('atlas-voz sin llave; parecidos:', near.join(', ') || '(ninguno)');
    return json({ error: `Falta ELEVENLABS_API_KEY en los secretos de Supabase. ${near.length ? `Encontré: ${near.join(', ')} (revise mayúsculas, espacios o guiones).` : 'No encontré ningún secreto parecido.'}` }, 503);
  }

  let body: { op?: string; text?: string; voice?: string; rate?: number };
  try { body = await req.json(); } catch { return json({ error: 'JSON inválido' }, 400); }

  if (body.op === 'voices') {
    const voices: { name: string; languageCode: string; tier: string }[] = [];
    const errors: string[] = [];
    if (elKey) {
      try { voices.push(...(await elVoices(elKey)).map((v) => ({ name: v.name, languageCode: v.name.slice(0, 5), tier: 'elevenlabs' }))); }
      catch (e) { errors.push(String(e)); }
    }
    if (gKey) {
      try { voices.push(...await googleVoices(gKey)); } catch (e) { errors.push(String(e)); }
    }
    if (!voices.length && errors.length) return json({ error: 'No pude traer las voces', detail: errors }, 502);
    return json({ voices, default: voices[0]?.name ?? DEFAULT_GOOGLE });
  }

  const text = String(body.text ?? '').trim().slice(0, MAX_CHARS);
  if (!text) return json({ error: 'Texto vacío' }, 400);
  const voice = String(body.voice ?? '');
  const rate = Number(body.rate ?? 1) || 1;

  // ElevenLabs si la voz elegida es suya, o si es la única llave, o si no se eligió voz.
  const useEl = elKey && (voice.startsWith('el-') || !gKey || !voice);
  try {
    return useEl ? await elSpeak(elKey, voice, text, rate) : await googleSpeak(gKey, voice, text, rate);
  } catch (e) {
    console.error(e);
    return json({ error: 'No pude generar la voz' }, 502);
  }
});
