// Atlas · voz. Convierte texto a voz con Google Cloud Text-to-Speech.
// Secretos: GOOGLE_TTS_API_KEY y ATLAS_APP_TOKEN (encabezado x-atlas-token).
// POST {text, voice?, rate?}  -> audio/mpeg
// POST {op:"voices"}          -> {voices:[{name, languageCode, tier}]} solo masculinas en español

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'content-type, x-atlas-token',
  'Access-Control-Allow-Methods': 'POST, OPTIONS',
};
const DEFAULT_VOICE = 'es-US-Neural2-B';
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

Deno.serve(async (req) => {
  if (req.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
  if (req.method !== 'POST') return json({ error: 'Método no permitido' }, 405);
  const expected = Deno.env.get('ATLAS_APP_TOKEN') ?? '';
  if (!expected || !safeEqual(req.headers.get('x-atlas-token') ?? '', expected)) return json({ error: 'No autorizado' }, 401);
  const key = Deno.env.get('GOOGLE_TTS_API_KEY');
  if (!key) return json({ error: 'Falta GOOGLE_TTS_API_KEY en los secretos de Supabase' }, 503);

  let body: { op?: string; text?: string; voice?: string; rate?: number };
  try { body = await req.json(); } catch { return json({ error: 'JSON inválido' }, 400); }

  if (body.op === 'voices') {
    const out: { name: string; languageCode: string; tier: string }[] = [];
    for (const lang of ['es-US', 'es-ES']) {
      const r = await fetch(`https://texttospeech.googleapis.com/v1/voices?languageCode=${lang}&key=${encodeURIComponent(key)}`);
      if (!r.ok) return json({ error: 'Google no respondió', status: r.status }, 502);
      const j = await r.json();
      for (const v of j.voices ?? []) {
        if (v.ssmlGender === 'MALE' && (v.languageCodes ?? []).some((c: string) => c.startsWith('es-'))) {
          out.push({ name: v.name, languageCode: v.languageCodes[0], tier: tierOf(v.name) });
        }
      }
    }
    out.sort((a, b) => (a.languageCode === 'es-US' ? 0 : 1) - (b.languageCode === 'es-US' ? 0 : 1) || TIER_ORDER.indexOf(a.tier) - TIER_ORDER.indexOf(b.tier) || a.name.localeCompare(b.name));
    return json({ voices: out, default: DEFAULT_VOICE });
  }

  const text = String(body.text ?? '').trim().slice(0, MAX_CHARS);
  if (!text) return json({ error: 'Texto vacío' }, 400);
  const voice = /^[a-z]{2}-[A-Z]{2}-[A-Za-z0-9-]+$/.test(String(body.voice ?? '')) ? String(body.voice) : DEFAULT_VOICE;
  const languageCode = voice.slice(0, 5);
  const rate = Math.min(1.4, Math.max(0.8, Number(body.rate ?? 1) || 1));
  const audioConfig: Record<string, unknown> = { audioEncoding: 'MP3', speakingRate: rate };
  if (!voice.includes('Chirp')) audioConfig.pitch = -2.0; // un poco más grave en voces que lo permiten

  const r = await fetch(`https://texttospeech.googleapis.com/v1/text:synthesize?key=${encodeURIComponent(key)}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ input: { text }, voice: { languageCode, name: voice }, audioConfig }),
  });
  if (!r.ok) {
    console.error('google tts', r.status, (await r.text()).slice(0, 300));
    return json({ error: 'Google no pudo generar la voz', status: r.status }, 502);
  }
  const j = await r.json();
  const bin = Uint8Array.from(atob(j.audioContent ?? ''), (c) => c.charCodeAt(0));
  return new Response(bin, { headers: { ...CORS, 'Content-Type': 'audio/mpeg', 'Cache-Control': 'no-store' } });
});
