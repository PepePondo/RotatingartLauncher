// PortHub: what the stand-in libsteam_api.so says when a game asks whether the player has it on Steam.
// It never answers by itself: PortHub asks Steam about the player's own account before it starts the game, and the launcher
// passes a confirmed yes on as PORTHUB_STEAM_OWNS="<app id>:<when Steam said so, in seconds>". It counts for that one app and
// for 30 days, for playing without internet. Without it, or for any other app or DLC, the answer is no.
// gen_steam_stub.py leaves out every function defined here.
#include <stdint.h>
#include <stdlib.h>
#include <time.h>

#define EXPORT __attribute__((visibility("default")))

static uint32_t confirmed_app(void) {
    const char *text = getenv("PORTHUB_STEAM_OWNS");
    char *end;
    if (!text) return 0;
    unsigned long long app = strtoull(text, &end, 10);
    if (end == text || *end != ':' || app == 0 || app > UINT32_MAX) return 0;
    const char *when = end + 1;
    long long at = strtoll(when, &end, 10);
    if (end == when || *end || at <= 0) return 0;
    long long age = (long long)time(NULL) - at;
    return age > -86400 && age < 30LL * 86400 ? (uint32_t)app : 0;
}

EXPORT int64_t SteamAPI_ISteamApps_BIsSubscribedApp(void *self, uint32_t app) {
    (void)self;
    return app != 0 && confirmed_app() == app;
}

// "The game that's running": the launcher only passes on the answer about that one.
EXPORT int64_t SteamAPI_ISteamApps_BIsSubscribed(void *self) {
    (void)self;
    return confirmed_app() != 0;
}
