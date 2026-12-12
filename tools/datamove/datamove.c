// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * datamove: moves an iDroid install's data (files/, shared_prefs/) to another install of
 * the app (a build under another package name), keeping what Android's own tar drops:
 *
 *   - the user.* extended attributes ikernel keeps Darwin's mode, owner, flags and blob
 *     links in (user.idroid.*, user.com.apple.*);
 *   - holes: files/disks/disk0s1 is 128 GiB long with a few MiB written, so only the
 *     written extents (SEEK_DATA / SEEK_HOLE) travel;
 *   - nanosecond access and modification times, symlinks as they are, FIFOs.
 *
 * Sockets are left out (whoever listens on one makes it anew). A file with more than one
 * link is copied as separate files, with a warning. Any error ends the run with status 2:
 * nothing is overwritten (files are created O_EXCL), so a failed unpack leaves a partial
 * copy to delete, never a damaged source.
 *
 * Usage, the app stopped on both sides (am force-stop):
 *   run-as OLD datamove pack files shared_prefs | run-as NEW datamove unpack
 *   run-as PKG datamove manifest files shared_prefs > LIST    compare two installs
 *
 * Stream (little-endian, both ends the same phone): "IDMOVE1\n", then records:
 *   u8 type ('D' directory, 'F' file, 'L' symlink, 'P' FIFO, 'E' end)
 *   u32 length, path (relative, no "." or ".." component)
 *   u32 mode (st_mode & 07777); i64 atime s, u32 atime ns; i64 mtime s, u32 mtime ns
 *   D, F: u32 count, then count x (u32 length, name, u32 length, value)
 *   F: u64 size, then extents (u64 offset, u64 length, bytes), ended by offset UINT64_MAX
 *   L: u32 length, target
 * A directory's mode and times are applied after everything in it is written.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#define MAGIC "IDMOVE1\n"
#define CHUNK (1u << 20)
#define END_OF_EXTENTS UINT64_MAX
#define MAX_PATH 4096
#define MAX_XATTR (1u << 20)

enum mode { PACK, MANIFEST };

static char data[CHUNK];
static FILE *out, *in;
static unsigned long long n_dirs, n_files, n_links, n_fifos, n_sockets, n_xattrs, n_hard, n_bytes;
static time_t last_report;

static void die(const char *what, const char *path) {
    fprintf(stderr, "datamove: %s %s: %s\n", what, path ? path : "", strerror(errno));
    exit(2);
}

static void fail(const char *what, const char *path) {
    fprintf(stderr, "datamove: %s %s\n", what, path ? path : "");
    exit(2);
}

static void report(int force) {
    time_t now = time(NULL);
    if (!force && now - last_report < 5) return;
    last_report = now;
    fprintf(stderr, "datamove: %llu dirs, %llu files, %llu symlinks, %llu FIFOs, %llu xattrs, "
            "%.2f GiB of data, %llu sockets left out, %llu multi-link files\n",
            n_dirs, n_files, n_links, n_fifos, n_xattrs, n_bytes / 1073741824.0, n_sockets, n_hard);
}

/* ---- the stream ---- */

static void put(const void *p, size_t n) {
    if (n && fwrite(p, 1, n, out) != n) die("write", "(stream)");
}
static void put8(uint8_t v) { put(&v, 1); }
static void put32(uint32_t v) { put(&v, 4); }
static void put64(uint64_t v) { put(&v, 8); }
static void put_bytes(const void *p, uint32_t n) { put32(n); put(p, n); }

static void get(void *p, size_t n) {
    if (n && fread(p, 1, n, in) != n) {
        if (feof(in)) fail("the stream ends early", NULL);
        die("read", "(stream)");
    }
}
static uint8_t get8(void) { uint8_t v; get(&v, 1); return v; }
static uint32_t get32(void) { uint32_t v; get(&v, 4); return v; }
static uint64_t get64(void) { uint64_t v; get(&v, 8); return v; }
static char *get_bytes(uint32_t max, uint32_t *len) {
    uint32_t n = get32();
    if (n > max) fail("a length in the stream is too large", NULL);
    char *p = malloc(n + 1);
    if (!p) die("malloc", NULL);
    get(p, n);
    p[n] = 0;
    if (len) *len = n;
    return p;
}

/* ---- extended attributes (user.* only: the only kind an app can set) ---- */

struct xattr { char *name; char *value; uint32_t len; };

static int by_name(const void *a, const void *b) {
    return strcmp(((const struct xattr *)a)->name, ((const struct xattr *)b)->name);
}

static size_t read_xattrs(int fd, const char *path, struct xattr **list) {
    char *names = NULL;
    ssize_t n;
    for (;;) {
        n = flistxattr(fd, NULL, 0);
        if (n < 0) {
            if (errno == ENOTSUP) { *list = NULL; return 0; }
            die("listxattr", path);
        }
        names = realloc(names, n + 1);
        if (!names) die("malloc", NULL);
        ssize_t got = flistxattr(fd, names, n);
        if (got >= 0) { n = got; break; }
        if (errno != ERANGE) die("listxattr", path);
    }
    size_t count = 0, cap = 0;
    struct xattr *xs = NULL;
    for (ssize_t i = 0; i < n; i += strlen(names + i) + 1) {
        const char *name = names + i;
        if (strncmp(name, "user.", 5) != 0) continue;
        char *value = NULL;
        ssize_t len;
        for (;;) {
            len = fgetxattr(fd, name, NULL, 0);
            if (len < 0) die("getxattr", path);
            if ((size_t)len > MAX_XATTR) fail("an extended attribute is too large on", path);
            value = realloc(value, len + 1);
            if (!value) die("malloc", NULL);
            ssize_t got = fgetxattr(fd, name, value, len);
            if (got >= 0) { len = got; break; }
            if (errno != ERANGE) die("getxattr", path);
        }
        if (count == cap) {
            cap = cap ? cap * 2 : 4;
            xs = realloc(xs, cap * sizeof *xs);
            if (!xs) die("malloc", NULL);
        }
        xs[count].name = strdup(name);
        xs[count].value = value;
        xs[count].len = (uint32_t)len;
        count++;
    }
    free(names);
    qsort(xs, count, sizeof *xs, by_name);
    *list = xs;
    return count;
}

static void free_xattrs(struct xattr *xs, size_t count) {
    for (size_t i = 0; i < count; i++) { free(xs[i].name); free(xs[i].value); }
    free(xs);
}

/* ---- the manifest: one line per entry, the same for two equal trees ---- */

static void print_escaped(const char *s, size_t n) {
    for (size_t i = 0; i < n; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c == '\\') fputs("\\\\", out);
        else if (c < 0x20 || c == 0x7f) fprintf(out, "\\x%02x", c);
        else fputc(c, out);
    }
}

static void print_hex(const char *s, size_t n) {
    for (size_t i = 0; i < n; i++) fprintf(out, "%02x", (unsigned char)s[i]);
}

static uint64_t mix(uint64_t h, const unsigned char *p, size_t n) {
    size_t i = 0;
    for (; i + 8 <= n; i += 8) {
        uint64_t w;
        memcpy(&w, p + i, 8);
        h = (h ^ w) * 0x9E3779B97F4A7C15ull;
        h ^= h >> 29;
    }
    for (; i < n; i++) {
        h = (h ^ p[i]) * 0x100000001B3ull;
    }
    return h;
}

/* ---- walking a tree ---- */

static int by_string(const void *a, const void *b) {
    return strcmp(*(char *const *)a, *(char *const *)b);
}

static void header(char type, const char *path, const struct stat *st) {
    put8((uint8_t)type);
    put_bytes(path, (uint32_t)strlen(path));
    put32(st->st_mode & 07777);
    put64((uint64_t)st->st_atim.tv_sec);
    put32((uint32_t)st->st_atim.tv_nsec);
    put64((uint64_t)st->st_mtim.tv_sec);
    put32((uint32_t)st->st_mtim.tv_nsec);
}

static void manifest_line(char type, const char *path, const struct stat *st,
                          struct xattr *xs, size_t nx) {
    fprintf(out, "%c\t%04o\t%lld.%09ld\t", type, (unsigned)(st->st_mode & 07777),
            (long long)st->st_mtim.tv_sec, (long)st->st_mtim.tv_nsec);
    print_escaped(path, strlen(path));
    fputc('\t', out);
    for (size_t i = 0; i < nx; i++) {
        if (i) fputc(',', out);
        fputs(xs[i].name, out);
        fputc('=', out);
        print_hex(xs[i].value, xs[i].len);
    }
}

static void put_xattrs(struct xattr *xs, size_t nx) {
    put32((uint32_t)nx);
    for (size_t i = 0; i < nx; i++) {
        put_bytes(xs[i].name, (uint32_t)strlen(xs[i].name));
        put_bytes(xs[i].value, xs[i].len);
    }
    n_xattrs += nx;
}

/* The written extents of a file, in order; pack sends them, manifest hashes them. */
static void extents(int fd, const char *path, const struct stat *st, enum mode mode) {
    off_t size = st->st_size, pos = 0;
    uint64_t hash = 0xcbf29ce484222325ull, written = 0;
    while (pos < size) {
        off_t start = lseek(fd, pos, SEEK_DATA);
        if (start < 0) {
            if (errno == ENXIO) break;                 // only a hole is left
            if (errno != EINVAL && errno != ENOTSUP) die("seek", path);
            start = pos;                                // no hole support: all of it
        }
        if (start >= size) break;
        off_t end = lseek(fd, start, SEEK_HOLE);
        if (end < 0 || end > size) end = size;
        if (end <= start) fail("the file's extents are not in order:", path);
        if (mode == PACK) { put64((uint64_t)start); put64((uint64_t)(end - start)); }
        uint64_t at[2] = { (uint64_t)start, (uint64_t)(end - start) };
        hash = mix(hash, (const unsigned char *)at, sizeof at);
        for (off_t off = start; off < end;) {
            size_t want = (size_t)(end - off < (off_t)CHUNK ? end - off : (off_t)CHUNK);
            ssize_t got = pread(fd, data, want, off);
            if (got < 0) { if (errno == EINTR) continue; die("read", path); }
            if (got == 0) fail("the file got shorter while it was read (is the app stopped?):", path);
            if (mode == PACK) put(data, (size_t)got);
            else hash = mix(hash, (const unsigned char *)data, (size_t)got);
            off += got;
            written += (uint64_t)got;
        }
        pos = end;
    }
    n_bytes += written;
    if (mode == PACK) put64(END_OF_EXTENTS);
    else fprintf(out, "\t%lld\t%llu\t%016llx", (long long)size, (unsigned long long)written,
                 (unsigned long long)hash);
}

static void walk(char *path, enum mode mode) {
    size_t len = strlen(path);
    struct stat st;
    if (lstat(path, &st) < 0) die("lstat", path);

    if (S_ISSOCK(st.st_mode)) { n_sockets++; return; }

    if (S_ISLNK(st.st_mode)) {
        char target[MAX_PATH];
        ssize_t n = readlink(path, target, sizeof target);
        if (n < 0) die("readlink", path);
        if ((size_t)n >= sizeof target) fail("a symlink's target is too long:", path);
        n_links++;
        if (mode == PACK) { header('L', path, &st); put_bytes(target, (uint32_t)n); }
        else { manifest_line('L', path, &st, NULL, 0); fputs("\t-> ", out); print_escaped(target, (size_t)n); fputc('\n', out); }
        return;
    }

    if (S_ISFIFO(st.st_mode)) {
        n_fifos++;
        if (mode == PACK) header('P', path, &st);
        else { manifest_line('P', path, &st, NULL, 0); fputc('\n', out); }
        return;
    }

    if (S_ISREG(st.st_mode)) {
        int fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        if (fd < 0) die("open", path);
        if (st.st_nlink > 1) {
            if (!n_hard) fprintf(stderr, "datamove: %s has %lu links; it is copied as a file of its own\n",
                                 path, (unsigned long)st.st_nlink);
            n_hard++;
        }
        struct xattr *xs;
        size_t nx = read_xattrs(fd, path, &xs);
        n_files++;
        if (mode == PACK) { header('F', path, &st); put_xattrs(xs, nx); put64((uint64_t)st.st_size); }
        else manifest_line('F', path, &st, xs, nx);
        extents(fd, path, &st, mode);
        if (mode == MANIFEST) fputc('\n', out);
        free_xattrs(xs, nx);
        close(fd);
        report(0);
        return;
    }

    if (!S_ISDIR(st.st_mode)) fail("not a file, directory, symlink, FIFO or socket:", path);

    int fd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) die("open", path);
    struct xattr *xs;
    size_t nx = read_xattrs(fd, path, &xs);
    n_dirs++;
    if (mode == PACK) { header('D', path, &st); put_xattrs(xs, nx); }
    else { manifest_line('D', path, &st, xs, nx); fputc('\n', out); }
    free_xattrs(xs, nx);

    DIR *dir = fdopendir(fd);
    if (!dir) die("opendir", path);
    size_t count = 0, cap = 0;
    char **names = NULL;
    for (;;) {
        errno = 0;
        struct dirent *e = readdir(dir);
        if (!e) {
            if (errno) die("readdir", path);
            break;
        }
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        if (count == cap) {
            cap = cap ? cap * 2 : 16;
            names = realloc(names, cap * sizeof *names);
            if (!names) die("malloc", NULL);
        }
        names[count++] = strdup(e->d_name);
    }
    closedir(dir);
    qsort(names, count, sizeof *names, by_string);
    for (size_t i = 0; i < count; i++) {
        size_t n = strlen(names[i]);
        if (len + 1 + n >= MAX_PATH) fail("a path is too long under", path);
        path[len] = '/';
        memcpy(path + len + 1, names[i], n + 1);
        walk(path, mode);
        path[len] = 0;
        free(names[i]);
    }
    free(names);
}

/* ---- unpack ---- */

static void check_path(const char *p) {
    if (!*p || *p == '/') fail("a path in the stream is not relative:", p);
    for (const char *s = p;;) {
        const char *slash = strchr(s, '/');
        size_t n = slash ? (size_t)(slash - s) : strlen(s);
        if (n == 0 || (n == 1 && s[0] == '.') || (n == 2 && s[0] == '.' && s[1] == '.'))
            fail("a path in the stream has an empty, . or .. component:", p);
        if (!slash) break;
        s = slash + 1;
    }
}

struct dir_fix { char *path; uint32_t mode; struct timespec times[2]; };

static void unpack(void) {
    char magic[sizeof MAGIC - 1];
    get(magic, sizeof magic);
    if (memcmp(magic, MAGIC, sizeof magic)) fail("this is not a datamove stream", NULL);

    struct dir_fix *dirs = NULL;
    size_t ndirs = 0, cap = 0;
    for (;;) {
        char type = (char)get8();
        if (type == 'E') break;
        if (type != 'D' && type != 'F' && type != 'L' && type != 'P') fail("unknown record in the stream", NULL);
        char *path = get_bytes(MAX_PATH - 1, NULL);
        check_path(path);
        uint32_t mode = get32() & 07777;
        struct timespec times[2];
        times[0].tv_sec = (time_t)get64(); times[0].tv_nsec = get32();
        times[1].tv_sec = (time_t)get64(); times[1].tv_nsec = get32();

        size_t nx = 0;
        struct xattr *xs = NULL;
        if (type == 'D' || type == 'F') {
            nx = get32();
            if (nx > 4096) fail("too many extended attributes for", path);
            xs = calloc(nx ? nx : 1, sizeof *xs);
            for (size_t i = 0; i < nx; i++) {
                xs[i].name = get_bytes(255, NULL);
                if (strncmp(xs[i].name, "user.", 5)) fail("an extended attribute outside user.* for", path);
                xs[i].value = get_bytes(MAX_XATTR, &xs[i].len);
            }
        }

        if (type == 'D') {
            if (mkdir(path, 0700) < 0) {
                struct stat st;
                if (errno != EEXIST || lstat(path, &st) < 0 || !S_ISDIR(st.st_mode)) die("mkdir", path);
            }
            int fd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (fd < 0) die("open", path);
            for (size_t i = 0; i < nx; i++)
                if (fsetxattr(fd, xs[i].name, xs[i].value, xs[i].len, 0) < 0) die("setxattr", path);
            close(fd);
            if (ndirs == cap) {
                cap = cap ? cap * 2 : 1024;
                dirs = realloc(dirs, cap * sizeof *dirs);
                if (!dirs) die("malloc", NULL);
            }
            dirs[ndirs].path = path;
            dirs[ndirs].mode = mode;
            dirs[ndirs].times[0] = times[0];
            dirs[ndirs].times[1] = times[1];
            ndirs++;
            path = NULL;   // kept for the end
            n_dirs++;
        } else if (type == 'F') {
            uint64_t size = get64();
            int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
            if (fd < 0) die("create", path);
            if (ftruncate(fd, (off_t)size) < 0) die("truncate", path);
            for (;;) {
                uint64_t off = get64();
                if (off == END_OF_EXTENTS) break;
                uint64_t len = get64();
                if (off > size || len > size - off) fail("an extent lies outside the file", path);
                while (len) {
                    size_t want = len < CHUNK ? (size_t)len : CHUNK;
                    get(data, want);
                    for (size_t done = 0; done < want;) {
                        ssize_t w = pwrite(fd, data + done, want - done, (off_t)(off + done));
                        if (w < 0) { if (errno == EINTR) continue; die("write", path); }
                        done += (size_t)w;
                    }
                    off += want;
                    len -= want;
                    n_bytes += want;
                }
            }
            for (size_t i = 0; i < nx; i++)
                if (fsetxattr(fd, xs[i].name, xs[i].value, xs[i].len, 0) < 0) die("setxattr", path);
            if (fchmod(fd, mode) < 0) die("chmod", path);
            if (futimens(fd, times) < 0) die("utimens", path);
            if (close(fd) < 0) die("close", path);
            n_files++;
            report(0);
        } else if (type == 'L') {
            char *target = get_bytes(MAX_PATH - 1, NULL);
            if (symlink(target, path) < 0) die("symlink", path);
            if (utimensat(AT_FDCWD, path, times, AT_SYMLINK_NOFOLLOW) < 0) die("utimens", path);
            free(target);
            n_links++;
        } else {
            if (mkfifo(path, 0600) < 0) die("mkfifo", path);
            if (chmod(path, mode) < 0) die("chmod", path);
            if (utimensat(AT_FDCWD, path, times, AT_SYMLINK_NOFOLLOW) < 0) die("utimens", path);
            n_fifos++;
        }
        n_xattrs += nx;
        if (xs) free_xattrs(xs, nx);
        free(path);
    }

    // Directories last, deepest first: their own modes may forbid writing in them, and
    // writing in them moves their times.
    for (size_t i = ndirs; i-- > 0;) {
        if (chmod(dirs[i].path, dirs[i].mode) < 0) die("chmod", dirs[i].path);
        if (utimensat(AT_FDCWD, dirs[i].path, dirs[i].times, AT_SYMLINK_NOFOLLOW) < 0) die("utimens", dirs[i].path);
        free(dirs[i].path);
    }
    free(dirs);
    sync();
}

int main(int argc, char **argv) {
    if (argc < 2) goto usage;
    out = stdout;
    in = stdin;
    static char outbuf[CHUNK], inbuf[CHUNK];
    setvbuf(out, outbuf, _IOFBF, sizeof outbuf);
    setvbuf(in, inbuf, _IOFBF, sizeof inbuf);
    umask(0);

    if (!strcmp(argv[1], "unpack") && argc == 2) {
        unpack();
        report(1);
        fprintf(stderr, "datamove: unpacked\n");
        return 0;
    }
    if ((!strcmp(argv[1], "pack") || !strcmp(argv[1], "manifest")) && argc > 2) {
        enum mode mode = strcmp(argv[1], "pack") ? MANIFEST : PACK;
        if (mode == PACK) put(MAGIC, sizeof MAGIC - 1);
        static char path[MAX_PATH];
        for (int i = 2; i < argc; i++) {
            size_t n = strlen(argv[i]);
            while (n > 1 && argv[i][n - 1] == '/') argv[i][--n] = 0;
            check_path(argv[i]);
            if (n >= MAX_PATH) fail("a path is too long:", argv[i]);
            memcpy(path, argv[i], n + 1);
            walk(path, mode);
        }
        if (mode == PACK) put8('E');
        if (fflush(out) != 0) die("write", "(output)");
        report(1);
        fprintf(stderr, "datamove: %s done\n", argv[1]);
        return 0;
    }
usage:
    fprintf(stderr, "usage: datamove pack PATH... | datamove unpack\n"
                    "       datamove manifest PATH... > LIST\n");
    return 1;
}
