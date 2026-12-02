// Atlas · actualizaciones de la app Android, sin pasar por GitHub en el celular.
// - La app pregunta {op:"check"} con x-atlas-token y recibe la última versión y un enlace firmado.
// - GitHub Actions sube cada APK nuevo identificándose con su token OIDC (sin secretos guardados):
//   {op:"upload_url", version_code} -> URL firmada para subir; {op:"publish", version_code, notes}.
import { createClient } from 'npm:@supabase/supabase-js@2';
import { createRemoteJWKSet, jwtVerify } from 'npm:jose@5';

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'content-type, x-atlas-token, authorization',
  'Access-Control-Allow-Methods': 'POST, OPTIONS',
};
const BUCKET = 'atlas-apk';
const REPO = 'marcosalexischaveroalvarez-cmyk/atlas-android';
const GH_ISSUER = 'https://token.actions.githubusercontent.com';
const JWKS = createRemoteJWKSet(new URL(`${GH_ISSUER}/.well-known/jwks`));

const supabase = createClient(Deno.env.get('SUPABASE_URL')!, Deno.env.get('SUPABASE_SERVICE_ROLE_KEY')!, {
  auth: { persistSession: false },
});

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { ...CORS, 'Content-Type': 'application/json' } });
}
function safeEqual(a: string, b: string) {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}

async function isOurCi(req: Request) {
  const auth = req.headers.get('authorization') ?? '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : '';
  if (!token) return false;
  try {
    const { payload } = await jwtVerify(token, JWKS, { issuer: GH_ISSUER, audience: 'atlas-update' });
    return payload.repository === REPO && payload.ref === 'refs/heads/main';
  } catch (e) {
    console.error('oidc', String(e));
    return false;
  }
}

Deno.serve(async (req) => {
  if (req.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
  if (req.method !== 'POST') return json({ error: 'Método no permitido' }, 405);

  let body: { op?: string; version_code?: number; notes?: string };
  try { body = await req.json(); } catch { return json({ error: 'JSON inválido' }, 400); }
  const vc = Math.trunc(Number(body.version_code));

  if (body.op === 'check') {
    const expected = Deno.env.get('ATLAS_APP_TOKEN') ?? '';
    if (!expected || !safeEqual(req.headers.get('x-atlas-token') ?? '', expected)) return json({ error: 'No autorizado' }, 401);
    const { data } = await supabase.from('atlas_app_release').select('version_code, path, notes')
      .order('version_code', { ascending: false }).limit(1);
    const last = data?.[0];
    if (!last) return json({ version_code: 0 });
    const { data: signed, error } = await supabase.storage.from(BUCKET)
      .createSignedUrl(last.path, 3600, { download: `atlas-${last.version_code}.apk` });
    if (error) return json({ error: error.message }, 500);
    return json({ version_code: last.version_code, notes: last.notes ?? '', url: signed.signedUrl });
  }

  if (body.op === 'upload_url' || body.op === 'publish') {
    if (!(await isOurCi(req))) return json({ error: 'No autorizado' }, 401);
    if (!(vc > 0)) return json({ error: 'version_code inválido' }, 400);
    const path = `atlas-${vc}.apk`;
    if (body.op === 'upload_url') {
      const { data, error } = await supabase.storage.from(BUCKET).createSignedUploadUrl(path, { upsert: true });
      if (error) return json({ error: error.message }, 500);
      return json({ url: data.signedUrl, path });
    }
    const notes = String(body.notes ?? '').slice(0, 500);
    const { error } = await supabase.from('atlas_app_release').upsert({ version_code: vc, path, notes });
    if (error) return json({ error: error.message }, 500);
    // Conservar solo las últimas 3 versiones en el almacenamiento.
    const { data: old } = await supabase.from('atlas_app_release').select('version_code, path')
      .order('version_code', { ascending: false }).range(3, 50);
    if (old?.length) {
      await supabase.storage.from(BUCKET).remove(old.map((o: { path: string }) => o.path));
      await supabase.from('atlas_app_release').delete().in('version_code', old.map((o: { version_code: number }) => o.version_code));
    }
    return json({ ok: true, version_code: vc });
  }

  return json({ error: 'Operación desconocida' }, 400);
});
