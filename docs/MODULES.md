# Optional modules (design only)

The core ships BusyBox + ash only. Python, Git, Curl, SQLite and a compiler are **not**
included, not built, and not downloaded. Their manifests exist as a design for optional,
independently removable add-ons:

```
runtime/modules/<id>/module.json      source of truth (copied into assets at build time)
app/src/main/assets/runtime/modules/  packaged copies, read by ModuleManager
```

`ModuleManager` lists the modules in the UI/status (`built in: 0 of 5`) and reports
`presentOnDevice = true` only when every `nativeLibs[].lib` exists in the app's
`nativeLibraryDir`. None do, so the status shows none built in.

| id | Name | Native library | Applets | Size (expected) | Notes |
|---|---|---|---|---|---|
| `python` | Python 3 | `libahura_module_python.so` | `python3` | large (10+ MB) | CPython for Android, no pip in core, C extensions only as native libs |
| `git` | Git | `libahura_module_git.so` (+ helper libs) | `git` | medium | needs `libcurl`/`libz`/`libssl` or a static build; network needs INTERNET permission in a separate build |
| `curl` | Curl | `libahura_module_curl.so` | `curl` | small–medium | TLS certificates in the workspace or assets; needs INTERNET permission |
| `sqlite` | SQLite | `libahura_module_sqlite.so` | `sqlite3` | small | CLI + library, single file databases in the workspace |
| `compiler` | C compiler | `libahura_module_tinycc.so` / `clang` | `cc`/`tcc` | medium–large | outputs would need to run inside the workspace, which W^X forbids — see below |

## Rules every module must follow

1. **Same W^X rule as BusyBox.** An executable is shipped as `libahura_module_<name>.so`
   in `app/src/main/jniLibs/arm64-v8a/`, packaged as `lib/arm64-v8a/...so` with
   `extractNativeLibs=true`, and run from the read-only `nativeLibraryDir`. Nothing is
   downloaded as an ELF into the workspace or app data and executed (Android 10+ blocks it
   and it would be a security hole).
2. **Independently removable.** Removing a module = deleting its `.so` file(s), its
   `module.json`, and its `.bin` link entry; the core must keep working with module list
   empty. No core code depends on a module.
3. **Applet links.** `EnvironmentManager.prepareWorkspace` creates `.bin/<applet>` links;
   module applets are linked to their own `libahura_module_*.so` with `argv[0]` set to the
   applet name.
4. **Bionic, PIE, 16 KB aligned.** Built with the same NDK (`-Wl,-z,max-page-size=16384`).
5. **GPL/licence check.** Git is GPL-2.0, Curl is MIT-like, Python PSF, SQLite public
   domain, TinyCC LGPL — update `NOTICE` when a module is added.
6. **Permissions are explicit.** Core has no `INTERNET` permission. A module build that
   needs the network (curl, git) adds it in a separate product flavour, not in the core.

## Compiler module caveat

A compiler's output is an ELF file. Running that output from the workspace is blocked on
Android 10+ (W^X). A compiler module can only be useful for (a) `-fsyntax-only`/assembly
output, (b) producing libraries that the app ships as native libs at build time, or
(c) running the output through a future interpreter. This is why the compiler module is
design-only and listed last.
