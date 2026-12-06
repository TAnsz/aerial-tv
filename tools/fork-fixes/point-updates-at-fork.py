#!/usr/bin/env python3
"""Rewrite Aerial's update endpoints to point at this fork's GitHub releases."""
import re, sys, pathlib

p = pathlib.Path(__file__).resolve().parents[2] / "app/src/main/java/app/orchard/tv/update/Updates.kt"
s = p.read_text(encoding="utf-8")
orig = s

FORK = "TAnsz/aerial-tv"

# 1) Endpoints. version.txt -> GitHub API JSON (parsed to the tag), notes stay official.
old_urls = '''    private const val VERSION_URL = "https://aerial.qust.me/download/version.txt"
    private const val NOTES_URL = "https://aerial.qust.me/download/notes.json"'''
new_urls = f'''    // This build is the com.ts.launcher fork of Aerial (aerial-tv issue #901), and its APKs are
    // not the ones aerial.qust.me serves: that copy is app.orchard.tv, which verify() below
    // rejects outright. Version and APK come from this fork's releases; the release notes stay
    // the upstream ones, so Control Center still explains what a version brought.
    private const val VERSION_URL = "https://api.github.com/repos/{FORK}/releases/latest"
    private const val NOTES_URL = "https://aerial.qust.me/download/notes.json"'''
if old_urls in s:
    s = s.replace(old_urls, new_urls)
elif new_urls.strip() in s or "api.github.com/repos/TAnsz/aerial-tv/releases/latest" in s:
    print("VERSION_URL already points at this fork")
else:
    sys.exit("VERSION_URL block not found and not already patched")

# 2) Parse the release JSON down to the version the checker compares.
old_read = '''    private fun read(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        LegacyUpdateTls.configure(appContext, c)
        c.connectTimeout = 8_000
        c.readTimeout = 10_000
        return try {
            c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
    }'''
new_read = '''    private fun read(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        LegacyUpdateTls.configure(appContext, c)
        // GitHub answers 403 to a request with no User-Agent.
        c.setRequestProperty("User-Agent", "Aerial")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 8_000
        c.readTimeout = 10_000
        val body = try {
            c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
        // The release JSON carries the version as tag_name ("v2.24"); the checker wants "2.24".
        // version.txt from the old endpoint was already plain, so both shapes are accepted.
        return if (body.trimStart().startsWith("{")) versionFromRelease(body) else body
    }

    /** The version in a GitHub release JSON, or a parse failure the checker retries on. */
    private fun versionFromRelease(json: String): String {
        val tag = runCatching { org.json.JSONObject(json).optString("tag_name") }.getOrNull().orEmpty()
        if (tag.isBlank()) error("no tag_name in the release")
        return tag.removePrefix("v").trim()
    }'''
if old_read in s:
    s = s.replace(old_read, new_read)
elif "versionFromRelease" in s:
    print("read() already parses the release JSON")
else:
    sys.exit("read() block not found and not already patched")

# 3) APK sources: this fork's release asset first, then the API's asset URL is not usable
#    without a token, so keep a direct download URL plus the upstream one as a last resort.
old_src = '''        val name = "aerial-${BuildConfig.FLAVOR}.apk"
        val sources = listOf(
            "https://aerial.qust.me/download/$name",
            "https://github.com/pengchujin/aerial-tv/releases/latest/download/$name",
        )'''
new_src = f'''        val name = "aerial-${{BuildConfig.FLAVOR}}.apk"
        // This fork's release first: it is the only one whose applicationId is com.ts.launcher.
        // aerial.qust.me serves app.orchard.tv, which verify() rejects; kept last so a build made
        // before this fork existed still reports something useful in the log.
        val sources = listOf(
            "https://github.com/{FORK}/releases/latest/download/$name",
            "https://aerial.qust.me/download/$name",
        )'''
if old_src in s:
    s = s.replace(old_src, new_src)
elif "github.com/TAnsz/aerial-tv/releases/latest/download" in s:
    print("APK sources already point at this fork")
else:
    sys.exit("sources block not found and not already patched")

if s == orig:
    print("nothing changed; already patched")
    sys.exit(0)

p.write_text(s, encoding="utf-8")
print("patched", p)
print("--- endpoints ---")
for line in s.splitlines():
    if "VERSION_URL" in line or "NOTES_URL" in line or "releases/latest/download" in line:
        print("  " + line.strip())
