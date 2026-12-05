import { createClient } from "npm:@supabase/supabase-js@2";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

const methods: Record<string, string> = {
  goodTypes: "WS31_GetBaseInfoGoodType",
  loadingTypes: "WS32_GetBaseInfoLoadingType",
  packingTypes: "WS33_GetBaseInfoPackingType",
  goods: "WS34_GetBaseInfoGood",
  provinceCities: "WS43_GetBaseInfoProvinceCity",
};

function utf16le(value: string): Uint8Array {
  const out = new Uint8Array(value.length * 2);
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    out[i * 2] = code & 0xff;
    out[i * 2 + 1] = code >>> 8;
  }
  return out;
}

function base64(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

async function makeHash(companyCode: string, password: string, salt: number): Promise<string> {
  const passwordDigest = new Uint8Array(await crypto.subtle.digest("SHA-512", utf16le(password)));
  const passwordHash = base64(passwordDigest);
  const digest = new Uint8Array(await crypto.subtle.digest(
    "SHA-512",
    utf16le(companyCode + passwordHash + String(salt)),
  ));
  return base64(digest);
}

function unwrap(raw: unknown): unknown {
  let value = raw as any;
  for (let i = 0; i < 3; i++) {
    if (value && typeof value === "object" && "d" in value) value = value.d;
    else break;
    if (typeof value === "string") {
      try { value = JSON.parse(value); } catch { break; }
    }
  }
  if (typeof value === "string") {
    try { value = JSON.parse(value); } catch { /* keep raw text for diagnostics */ }
  }
  return value;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") {
    return Response.json({ error: "method_not_allowed" }, { status: 405, headers: cors });
  }

  try {
    const auth = req.headers.get("Authorization");
    if (!auth?.startsWith("Bearer ")) {
      return Response.json({ error: "unauthorized" }, { status: 401, headers: cors });
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const publishable = Deno.env.get("SUPABASE_ANON_KEY") ??
      JSON.parse(Deno.env.get("SUPABASE_PUBLISHABLE_KEYS") ?? "{}").default;
    if (!supabaseUrl || !publishable) {
      return Response.json({ error: "supabase_environment_incomplete" }, { status: 500, headers: cors });
    }
    const supabase = createClient(supabaseUrl, publishable, {
      global: { headers: { Authorization: auth } },
      auth: { persistSession: false, autoRefreshToken: false },
    });
    const { data: userData, error: userError } = await supabase.auth.getUser();
    if (userError || !userData.user) {
      return Response.json({ error: "invalid_session" }, { status: 401, headers: cors });
    }

    const body = await req.json();
    const kind = String(body.kind ?? "");
    const method = methods[kind];
    if (!method) {
      return Response.json({ error: "unsupported_base_info_kind" }, { status: 400, headers: cors });
    }

    const companyCode = Deno.env.get("UTCMS_COMPANY_CODE") ?? "";
    const password = Deno.env.get("UTCMS_SERVICE_PASSWORD") ?? "";
    if (!companyCode || !password) {
      return Response.json({
        error: "utcms_service_credentials_not_configured",
        message: "اعتبارنامه فنی UTCMS در Secrets پروژه تنظیم نشده است.",
      }, { status: 503, headers: cors });
    }

    const salt = crypto.getRandomValues(new Uint32Array(1))[0] % 2147483647;
    const hashedValue = await makeHash(companyCode, password, salt);
    const response = await fetch(`https://services2.sipaad.ir/ITMBOL.asmx/${method}`, {
      method: "POST",
      headers: { "Content-Type": "application/json; charset=utf-8", "Accept": "application/json" },
      body: JSON.stringify({ CompanyCode: companyCode, Salt: salt, HashedValue: hashedValue }),
      signal: AbortSignal.timeout(25000),
    });
    const raw = await response.text();
    if (!response.ok) {
      return Response.json({
        error: "utcms_http_error",
        message: `پاسخ سرویس UTCMS: HTTP ${response.status}`,
      }, { status: 502, headers: cors });
    }

    let parsed: unknown;
    try { parsed = JSON.parse(raw); } catch {
      return Response.json({ error: "utcms_invalid_json", message: "پاسخ سرویس UTCMS JSON معتبر نیست." }, { status: 502, headers: cors });
    }
    const data = unwrap(parsed) as any;
    const errorCode = data?.ErrCode ?? data?.ExceptionCnt?.ErrCode ?? data?.ExceptionCnt?.ErrorCode;
    if (errorCode !== undefined && errorCode !== null) {
      const errorText = data?.ErrDesc ?? data?.ExceptionCnt?.ErrDesc ?? data?.ExceptionCnt?.ErrorDesc ?? "خطای سرویس UTCMS";
      return Response.json({
        error: "utcms_service_error",
        code: String(errorCode),
        message: String(errorText),
      }, { status: 502, headers: cors });
    }
    return Response.json({ data }, { headers: cors });
  } catch (error) {
    console.error("utcms-baseinfo error", error);
    return Response.json({ error: "request_failed", message: "ارتباط با سرویس UTCMS ناموفق بود." }, { status: 502, headers: cors });
  }
});
