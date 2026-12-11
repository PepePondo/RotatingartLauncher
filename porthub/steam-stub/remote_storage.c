// PortHub: Steam Cloud's file calls (ISteamRemoteStorage) for the stand-in libsteam_api.so, backed by a folder.
// Some games keep their saves only in Steam Cloud (Axiom Verge writes Save0.sav and Settings.xml through
// FileWrite), so a stub that answers "failed" loses every save. Here the files go to $HOME, which the launcher
// sets to Internal storage/PortHub/<Game>/Saves for games PortHub starts: the same names and layout Steam Cloud
// uses, so PortHub's Steam Cloud download (the recipe maps the cloud root there) is read by the game.
// gen_steam_stub.py leaves out every function defined here.
#include <dirent.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

static const char *root_dir(void) {
    const char *home = getenv("HOME");
    return (home && *home) ? home : ".";
}

// Steam Cloud names are relative ("Save0.sav", "profile1/saves/x"); refuse anything that climbs out.
static int path_for(const char *name, char *out, size_t size) {
    if (!name || !*name || name[0] == '/' || strstr(name, "..")) return 0;
    int n = snprintf(out, size, "%s/%s", root_dir(), name);
    if (n <= 0 || (size_t)n >= size) return 0;
    for (char *p = out; *p; p++) if (*p == '\\') *p = '/';
    return 1;
}

static void make_parents(char *path) {
    for (char *p = path + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        mkdir(path, 0775);
        *p = '/';
    }
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_FileWrite(void *self, const char *name, const void *data, int32_t size) {
    (void)self;
    char path[4096], tmp[4200];
    if (size < 0 || (size > 0 && !data) || !path_for(name, path, sizeof path)) return 0;
    make_parents(path);
    snprintf(tmp, sizeof tmp, "%s.porthub-tmp", path);
    FILE *f = fopen(tmp, "wb");
    if (!f) return 0;
    int ok = size == 0 || fwrite(data, 1, (size_t)size, f) == (size_t)size;
    ok = (fclose(f) == 0) && ok;
    if (!ok || rename(tmp, path) != 0) { unlink(tmp); return 0; }
    return 1;
}

EXPORT int32_t SteamAPI_ISteamRemoteStorage_FileRead(void *self, const char *name, void *data, int32_t size) {
    (void)self;
    char path[4096];
    if (size <= 0 || !data || !path_for(name, path, sizeof path)) return 0;
    FILE *f = fopen(path, "rb");
    if (!f) return 0;
    size_t n = fread(data, 1, (size_t)size, f);
    fclose(f);
    return (int32_t)n;
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_FileExists(void *self, const char *name) {
    (void)self;
    char path[4096];
    struct stat st;
    return path_for(name, path, sizeof path) && stat(path, &st) == 0 && S_ISREG(st.st_mode);
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_FilePersisted(void *self, const char *name) {
    return SteamAPI_ISteamRemoteStorage_FileExists(self, name);
}

EXPORT int32_t SteamAPI_ISteamRemoteStorage_GetFileSize(void *self, const char *name) {
    (void)self;
    char path[4096];
    struct stat st;
    if (!path_for(name, path, sizeof path) || stat(path, &st) != 0 || !S_ISREG(st.st_mode)) return 0;
    return st.st_size > INT32_MAX ? INT32_MAX : (int32_t)st.st_size;
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_GetFileTimestamp(void *self, const char *name) {
    (void)self;
    char path[4096];
    struct stat st;
    if (!path_for(name, path, sizeof path) || stat(path, &st) != 0) return 0;
    return (int64_t)st.st_mtime;
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_FileDelete(void *self, const char *name) {
    (void)self;
    char path[4096];
    return path_for(name, path, sizeof path) && unlink(path) == 0;
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_FileForget(void *self, const char *name) {
    return SteamAPI_ISteamRemoteStorage_FileExists(self, name);
}

// File listing: only the top level of the folder (the files a game wrote by bare name), which covers games that
// enumerate their slots; the launcher's own files there (.mono, dot-files) are left out.
static char list_names[256][256];
static int32_t list_sizes[256];

static int32_t refresh_list(void) {
    int32_t count = 0;
    DIR *d = opendir(root_dir());
    if (!d) return 0;
    struct dirent *e;
    char path[4096];
    struct stat st;
    while ((e = readdir(d)) && count < 256) {
        if (e->d_name[0] == '.' || strstr(e->d_name, ".porthub-tmp")) continue;
        snprintf(path, sizeof path, "%s/%s", root_dir(), e->d_name);
        if (stat(path, &st) != 0 || !S_ISREG(st.st_mode)) continue;
        snprintf(list_names[count], sizeof list_names[count], "%s", e->d_name);
        list_sizes[count] = st.st_size > INT32_MAX ? INT32_MAX : (int32_t)st.st_size;
        count++;
    }
    closedir(d);
    return count;
}

static int32_t list_count = -1;

EXPORT int32_t SteamAPI_ISteamRemoteStorage_GetFileCount(void *self) {
    (void)self;
    list_count = refresh_list();
    return list_count;
}

EXPORT const char *SteamAPI_ISteamRemoteStorage_GetFileNameAndSize(void *self, int32_t index, int32_t *size) {
    (void)self;
    if (list_count < 0) list_count = refresh_list();
    if (index < 0 || index >= list_count) { if (size) *size = 0; return ""; }
    if (size) *size = list_sizes[index];
    return list_names[index];
}

EXPORT int64_t SteamAPI_ISteamRemoteStorage_IsCloudEnabledForAccount(void *self) { (void)self; return 1; }
EXPORT int64_t SteamAPI_ISteamRemoteStorage_IsCloudEnabledForApp(void *self) { (void)self; return 1; }

EXPORT int64_t SteamAPI_ISteamRemoteStorage_GetQuota(void *self, uint64_t *total, uint64_t *available) {
    (void)self;
    if (total) *total = 1ull << 30;
    if (available) *available = 1ull << 30;
    return 1;
}
