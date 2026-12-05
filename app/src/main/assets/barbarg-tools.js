/*
 * Barbarg tools: pure functions (no DOM access) for validation, CSV/XLSX import
 * and duplicate detection. Works in the Android WebView and in Node (tests).
 * XLSX reading needs DecompressionStream('deflate-raw') (Chromium 103+ / Node 18+).
 */
(function (root) {
  'use strict';

  /* ---------- digits and normalization ---------- */
  function normalizeDigits(value) {
    return String(value == null ? '' : value)
      .replace(/[۰-۹]/g, function (c) { return String(c.charCodeAt(0) - 0x06f0); })
      .replace(/[٠-٩]/g, function (c) { return String(c.charCodeAt(0) - 0x0660); })
      .replace(/[\u200c\u200e\u200f\u202a-\u202e]/g, '')
      .replace(/ي/g, 'ی').replace(/ك/g, 'ک')
      .trim();
  }

  function onlyDigits(value) {
    return normalizeDigits(value).replace(/[\s\-_.,،]/g, '');
  }

  /* ---------- Iranian national code (checksum) ---------- */
  function isValidNationalCode(code) {
    var c = onlyDigits(code);
    if (!/^\d{10}$/.test(c)) return false;
    if (/^(\d)\1{9}$/.test(c)) return false;
    var sum = 0;
    for (var i = 0; i < 9; i++) sum += Number(c[i]) * (10 - i);
    var r = sum % 11;
    var check = Number(c[9]);
    return r < 2 ? check === r : check === 11 - r;
  }

  /* Excel often drops leading zeros of numeric cells. */
  function fixNationalCode(raw) {
    var c = onlyDigits(raw);
    if (/^\d{8,9}$/.test(c)) return { value: ('0000000000' + c).slice(-10), padded: true };
    return { value: c, padded: false };
  }

  /* ---------- mobile ---------- */
  function normalizeMobile(raw) {
    var m = onlyDigits(raw).replace(/^\+/, '');
    if (/^0098\d{10}$/.test(m)) m = '0' + m.slice(4);
    else if (/^98\d{10}$/.test(m)) m = '0' + m.slice(2);
    else if (/^9\d{9}$/.test(m)) m = '0' + m;
    return m;
  }
  function isValidMobile(raw) {
    return /^09\d{9}$/.test(normalizeMobile(raw));
  }

  /* ---------- driver validation ---------- */
  function validateDriver(rec) {
    var errors = [], warnings = [];
    var nat = fixNationalCode(rec.d_national);
    if (!nat.value) errors.push('کد ملی خالی است');
    else if (!isValidNationalCode(nat.value)) errors.push('کد ملی نامعتبر است (رقم کنترل یا طول)');
    else if (nat.padded) warnings.push('صفر ابتدای کد ملی اضافه شد');
    var mob = normalizeMobile(rec.d_phone);
    if (!mob) errors.push('شماره همراه خالی است');
    else if (!isValidMobile(mob)) errors.push('شماره همراه نامعتبر است');
    if (!String(rec.d_name || '').trim()) errors.push('نام راننده خالی است');
    return { errors: errors, warnings: warnings, national: nat.value, mobile: mob };
  }

  /* ---------- BOL validation before issuance ---------- */
  function toNumber(x) {
    var n = Number(onlyDigits(x).replace(/[^\d.]/g, ''));
    return isFinite(n) ? n : NaN;
  }

  function validateBol(b) {
    var e = [], w = [];
    function req(label, v) { if (!String(v == null ? '' : v).trim()) e.push(label + ' خالی است'); }
    if (!isValidNationalCode(b.DriverNationalCode)) e.push('کد ملی راننده نامعتبر است');
    req('نام راننده', b.DriverName);
    req('نام فرستنده', b.SenderName); req('نام گیرنده', b.RecieverName);
    if (!isValidMobile(b.SenderMobile)) e.push('همراه فرستنده نامعتبر است');
    if (!isValidMobile(b.RecieverMobile)) e.push('همراه گیرنده نامعتبر است');
    if (b.SenderNationalID && !isValidNationalCode(b.SenderNationalID)) e.push('کد ملی فرستنده نامعتبر است');
    if (b.RecieverNationalID && !isValidNationalCode(b.RecieverNationalID)) e.push('کد ملی گیرنده نامعتبر است');
    req('مبدأ', b.LoadingPlaceAddress); req('مقصد', b.OffLoadingPlaceAddress);
    req('کالا', b.GoodName);
    var goods = (((b.Goods || {}).BOLGoodCnt) || [])[0] || {};
    var weight = toNumber(goods.WeightKg);
    if (!(weight > 0)) e.push('وزن کالا باید بزرگ‌تر از صفر باشد');
    else if (weight > 100000) w.push('وزن بیش از ۱۰۰ تن است؛ مقدار را دوباره بررسی کنید');
    var fare = toNumber(b.Freightage);
    if (b.Freightage !== undefined && b.Freightage !== '' && !(fare >= 0)) e.push('کرایه عدد معتبر نیست');
    if (b.LoadingPlaceAddress && b.LoadingPlaceAddress === b.OffLoadingPlaceAddress) w.push('مبدأ و مقصد یکسان‌اند');
    var d = onlyDigits(b.TransportDate || b.IssueDate).replace(/\D/g, '');
    if (!/^(13|14)\d{6}$/.test(d)) e.push('تاریخ حمل (شمسی، مثل 1405/09/15) نامعتبر است');
    return { errors: e, warnings: w };
  }

  /* ---------- CSV ---------- */
  function parseCsv(text) {
    text = String(text || '').replace(/^\uFEFF/, '');
    var first = text.split(/\r?\n/, 1)[0] || '';
    var delim = ',';
    var best = -1;
    [',', ';', '\t', '،'].forEach(function (d) {
      var n = first.split(d).length;
      if (n > best) { best = n; delim = d; }
    });
    var rows = [], row = [], cell = '', q = false;
    for (var i = 0; i < text.length; i++) {
      var ch = text[i];
      if (q) {
        if (ch === '"') {
          if (text[i + 1] === '"') { cell += '"'; i++; } else q = false;
        } else cell += ch;
      } else if (ch === '"') q = true;
      else if (ch === delim) { row.push(cell); cell = ''; }
      else if (ch === '\n' || ch === '\r') {
        if (ch === '\r' && text[i + 1] === '\n') i++;
        row.push(cell); cell = '';
        rows.push(row); row = [];
      } else cell += ch;
    }
    if (cell !== '' || row.length) { row.push(cell); rows.push(row); }
    return rows.filter(function (r) { return r.some(function (c) { return String(c).trim() !== ''; }); });
  }

  /* ---------- XLSX (zip + sheet xml, no dependencies) ---------- */
  function u16(v, o) { return v[o] | (v[o + 1] << 8); }
  function u32(v, o) { return (v[o] | (v[o + 1] << 8) | (v[o + 2] << 16) | (v[o + 3] << 24)) >>> 0; }

  function zipEntries(buf) {
    var v = new Uint8Array(buf);
    var eocd = -1;
    for (var i = v.length - 22; i >= Math.max(0, v.length - 65557); i--) {
      if (u32(v, i) === 0x06054b50) { eocd = i; break; }
    }
    if (eocd < 0) throw new Error('فایل Excel معتبر نیست (zip)');
    var count = u16(v, eocd + 10), off = u32(v, eocd + 16), map = {};
    var dec = new TextDecoder('utf-8');
    for (var n = 0; n < count; n++) {
      if (u32(v, off) !== 0x02014b50) throw new Error('ساختار zip خراب است');
      var method = u16(v, off + 10), csize = u32(v, off + 20);
      var nlen = u16(v, off + 28), xlen = u16(v, off + 30), clen = u16(v, off + 32);
      var lho = u32(v, off + 42);
      var name = dec.decode(v.subarray(off + 46, off + 46 + nlen));
      map[name] = { method: method, csize: csize, lho: lho };
      off += 46 + nlen + xlen + clen;
    }
    return { v: v, map: map };
  }

  async function zipRead(z, name) {
    var e = z.map[name];
    if (!e) return null;
    var v = z.v, h = e.lho;
    if (u32(v, h) !== 0x04034b50) throw new Error('ساختار zip خراب است');
    var start = h + 30 + u16(v, h + 26) + u16(v, h + 28);
    var data = v.subarray(start, start + e.csize);
    var out;
    if (e.method === 0) out = data;
    else if (e.method === 8) {
      if (typeof DecompressionStream === 'undefined') throw new Error('این نسخه WebView از خواندن Excel پشتیبانی نمی‌کند؛ فایل را CSV ذخیره کنید');
      var ds = new DecompressionStream('deflate-raw');
      var stream = new Blob([data]).stream().pipeThrough(ds);
      out = new Uint8Array(await new Response(stream).arrayBuffer());
    } else throw new Error('روش فشرده‌سازی zip پشتیبانی نمی‌شود');
    return new TextDecoder('utf-8').decode(out);
  }

  function xmlDecode(s) {
    return s.replace(/&#x([0-9a-f]+);/gi, function (m, h) { return String.fromCodePoint(parseInt(h, 16)); })
      .replace(/&#(\d+);/g, function (m, d) { return String.fromCodePoint(parseInt(d, 10)); })
      .replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&amp;/g, '&');
  }
  function textOf(xml) {
    var out = '', re = /<t(?:\s[^>]*)?>([\s\S]*?)<\/t>/g, m;
    while ((m = re.exec(xml))) out += m[1];
    return xmlDecode(out);
  }
  function colIndex(ref) {
    var letters = (/^[A-Z]+/i.exec(ref) || [''])[0].toUpperCase(), n = 0;
    for (var i = 0; i < letters.length; i++) n = n * 26 + (letters.charCodeAt(i) - 64);
    return n - 1;
  }

  async function parseXlsx(buf) {
    var z = zipEntries(buf);
    var wb = await zipRead(z, 'xl/workbook.xml');
    if (!wb) throw new Error('فایل Excel معتبر نیست (workbook)');
    var rels = (await zipRead(z, 'xl/_rels/workbook.xml.rels')) || '';
    var sheetTag = /<sheet\b[^>]*>/.exec(wb);
    var target = 'worksheets/sheet1.xml';
    if (sheetTag) {
      var rid = /r:id="([^"]+)"/.exec(sheetTag[0]);
      if (rid) {
        var re = new RegExp('<Relationship\\b[^>]*Id="' + rid[1] + '"[^>]*>');
        var rel = re.exec(rels);
        var t = rel && /Target="([^"]+)"/.exec(rel[0]);
        if (t) target = t[1].replace(/^\/?(xl\/)?/, '');
      }
    }
    var sheet = await zipRead(z, 'xl/' + target);
    if (sheet == null) throw new Error('برگه اول Excel پیدا نشد');
    var shared = [];
    var ss = await zipRead(z, 'xl/sharedStrings.xml');
    if (ss) {
      var sre = /<si\b[^>]*>([\s\S]*?)<\/si>/g, sm;
      while ((sm = sre.exec(ss))) shared.push(textOf(sm[1]));
    }
    var rows = [], rowRe = /<row\b[^>]*>([\s\S]*?)<\/row>/g, rm;
    while ((rm = rowRe.exec(sheet))) {
      var cells = [], cellRe = /<c\b([^>]*?)(?:\/>|>([\s\S]*?)<\/c>)/g, cm;
      while ((cm = cellRe.exec(rm[1]))) {
        var attrs = cm[1], body = cm[2] || '';
        var ref = /r="([^"]+)"/.exec(attrs);
        var type = (/t="([^"]+)"/.exec(attrs) || [])[1];
        var idx = ref ? colIndex(ref[1]) : cells.length;
        var val = '';
        var vm = /<v>([\s\S]*?)<\/v>/.exec(body);
        if (type === 's' && vm) val = shared[Number(vm[1])] || '';
        else if (type === 'inlineStr') val = textOf(body);
        else if (vm) val = xmlDecode(vm[1]);
        while (cells.length < idx) cells.push('');
        cells[idx] = val;
      }
      if (cells.some(function (c) { return String(c).trim() !== ''; })) rows.push(cells);
    }
    return rows;
  }

  /* ---------- mapping rows to drivers ---------- */
  var HEADERS = {
    d_name: ['نام و نام خانوادگی', 'نام راننده', 'راننده', 'نام', 'name', 'driver'],
    d_national: ['کد ملی', 'کدملی', 'کد ملی راننده', 'national', 'nationalcode', 'national_code'],
    d_phone: ['موبایل', 'همراه', 'شماره همراه', 'تلفن همراه', 'mobile', 'phone'],
    v_plate: ['پلاک', 'شماره پلاک', 'plate'],
    v_capacity: ['ظرفیت', 'capacity'],
    v_type: ['نوع بارگیر', 'نوع خودرو', 'بارگیر', 'type']
  };

  function headerKey(h) {
    var n = normalizeDigits(h).replace(/\s+/g, ' ').toLowerCase();
    for (var k in HEADERS) {
      if (HEADERS[k].some(function (x) { return normalizeDigits(x).toLowerCase() === n; })) return k;
    }
    return null;
  }

  /* rows[0] must be the header row. Returns {records, errors}. */
  function mapDriverRows(rows, existingNationals) {
    var out = { records: [], rejected: [], missingColumns: [] };
    if (!rows.length) { out.missingColumns = ['d_national', 'd_phone', 'd_name']; return out; }
    var cols = {};
    rows[0].forEach(function (h, i) { var k = headerKey(h); if (k && cols[k] === undefined) cols[k] = i; });
    ['d_name', 'd_national', 'd_phone'].forEach(function (k) { if (cols[k] === undefined) out.missingColumns.push(k); });
    if (out.missingColumns.length) return out;
    var seen = {};
    (existingNationals || []).forEach(function (n) { seen[onlyDigits(n)] = 'existing'; });
    for (var r = 1; r < rows.length; r++) {
      var row = rows[r];
      var rec = {};
      Object.keys(cols).forEach(function (k) { rec[k] = String(row[cols[k]] == null ? '' : row[cols[k]]).trim(); });
      var v = validateDriver(rec);
      var line = r + 1;
      if (v.errors.length) { out.rejected.push({ line: line, reason: v.errors.join('، '), rec: rec }); continue; }
      if (seen[v.national]) {
        out.rejected.push({ line: line, reason: seen[v.national] === 'existing' ? 'تکراری (قبلاً ذخیره شده)' : 'تکراری در همین فایل', rec: rec });
        continue;
      }
      seen[v.national] = 'file';
      rec.d_national = v.national; rec.d_phone = v.mobile;
      out.records.push({ line: line, rec: rec, warnings: v.warnings });
    }
    return out;
  }

  var api = {
    normalizeDigits: normalizeDigits, isValidNationalCode: isValidNationalCode, fixNationalCode: fixNationalCode,
    normalizeMobile: normalizeMobile, isValidMobile: isValidMobile, validateDriver: validateDriver,
    validateBol: validateBol, parseCsv: parseCsv, parseXlsx: parseXlsx,
    mapDriverRows: mapDriverRows
  };
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.BarbargTools = api;
})(typeof window !== 'undefined' ? window : globalThis);
