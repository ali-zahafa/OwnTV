# OwnTV Private Playlist Hub

صفحة ويب خاصة بك (مجانية على Cloudflare Workers + KV) لإضافة قوائمك من المتصفح في أي وقت **بدون** فتح التطبيق أو مسح QR Code:

- **Xtream Codes**
- **M3U URL**
- **رفع ملف M3U / M3U8** (يُخزّن بشكل خاص ويُخدّم عبر رابط HTTPS محمي بالـ Token)
- **Stalker Portal**

## خطوات النشر (مرة واحدة فقط)

1. ثبّت Wrangler وسجّل الدخول إلى Cloudflare:
   ```bash
   npx wrangler login
   ```
2. أنشئ KV Namespace وضع الـ `id` الناتج داخل `wrangler.toml`:
   ```bash
   npx wrangler kv namespace create PORTAL_KV
   ```
3. حدّد كلمة المرور / الـ Token السري وارفع الصفحة:
   ```bash
   npx wrangler secret put PORTAL_PASSWORD
   npx wrangler deploy
   ```

## الربط مع تطبيق OwnTV (مرة واحدة فقط)

1. افتح التطبيق → **Settings › App › Private playlist hub (صفحتي الخاصة للقوائم)**.
2. أدخل رابط الـ Manifest:
   `https://<your-worker>.workers.dev/api/manifest`
3. أدخل نفس قيمة `PORTAL_PASSWORD` في خانة **Access token**.
4. اضغط **Sync now** أو اترك **Auto-sync on startup** مفعّلاً.

بعد كده، أي قائمة تضيفها من صفحتك الخاصة على الموبايل أو الكمبيوتر هتنزل تلقائياً في التطبيق عند فتحه (وكلها بتمر تلقائياً على فلتر المحتوى للكبار لو مفعّله!).
