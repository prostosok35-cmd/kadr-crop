const APK_PATH = "/kadr-crop-v1.6.0.apk";

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === APK_PATH || url.pathname === "/download") {
      const assetUrl = new URL(APK_PATH, url);
      const assetResponse = await env.ASSETS.fetch(new Request(assetUrl.toString(), request));
      if (!assetResponse.ok) {
        return new Response("APK not found", { status: 404 });
      }
      const headers = new Headers(assetResponse.headers);
      headers.set("Content-Type", "application/vnd.android.package-archive");
      headers.set("Content-Disposition", 'attachment; filename="kadr-crop-v1.6.0.apk"');
      headers.set("Cache-Control", "public, max-age=3600");
      return new Response(assetResponse.body, {
        status: assetResponse.status,
        statusText: assetResponse.statusText,
        headers,
      });
    }

    return env.ASSETS.fetch(request);
  },
};
