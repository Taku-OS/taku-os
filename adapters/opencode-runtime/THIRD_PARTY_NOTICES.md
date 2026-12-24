# OpenCode runtime

The bootstrap script downloads the ARM64 archives pinned in `runtime.lock.json`.
The archives and the staged files stay in the ignored `downloads/` directory.
This adapter does not bundle them in the repository or the system image.

Before redistributing a binary or ROM, review the exact release contents,
including dependencies embedded in the OpenCode executable. Preserve their
notices and license texts and arrange for corresponding source and build
materials where required. See the [repository notice](../../NOTICE).

## OpenCode 2.6.6

[Release](https://github.com/anomalyco/opencode/releases/tag/v2.6.6) ·
[Source and MIT license](https://github.com/anomalyco/opencode/blob/v2.6.6/LICENSE)

The development installer changes only the ELF interpreter path to
`/data/local/agentos/oc-ld`. Pixel Nightly downloads the unmodified executable
and starts it through the ROM's musl loader.

```text
MIT License

Copyright (c) 2025 opencode

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Alpine Linux 3.25 AArch64

### musl 1.2.6-r7

The loader `ld-musl-aarch64.so.1` is also used as `libc.musl-aarch64.so.1`
through a relative symlink. The library is unchanged.
See the [Alpine build recipe and patches](https://gitlab.alpinelinux.org/alpine/aports/-/tree/68e3a21a1aa6cc7d2b493f6dcf2e3489d85bccac/main/musl)
and the [musl copyright file](https://git.musl-libc.org/cgit/musl/tree/COPYRIGHT?h=v1.2.6)
for contributor credits and component-specific terms, including BSD notices.

```text
Copyright © 2005-2020 Rich Felker, et al.

Permission is hereby granted, free of charge, to any person obtaining
a copy of this software and associated documentation files (the
"Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to
permit persons to whom the Software is furnished to do so, subject to
the following conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,
TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE
SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
```

### GCC runtime libraries 15.2.0-r9

The staged files are unmodified copies of `libgcc_s.so.1` from `libgcc`
and `libstdc++.so.6.0.34` from `libstdc++` (staged as `libstdc++.so.6`).
The Alpine packages identify the GCC source package as
`GPL-2.0-or-later AND LGPL-2.1-or-later`. Consult the individual source
notices for the applicable library terms, including the
[GCC Runtime Library Exception 3.1](https://www.gnu.org/licenses/gcc-exception-3.1.html)
where specified. The exception does not remove the libraries' own notices.

- [Alpine GCC build recipe and patches](https://gitlab.alpinelinux.org/alpine/aports/-/tree/21530a8b7b00b34c648a6b3744d461f32203a885/main/gcc)
- [GCC 15.2.0 source](https://gcc.gnu.org/pub/gcc/releases/gcc-15.2.0/)
- [libstdc++ license and exception](https://gcc.gnu.org/onlinedocs/libstdc++/manual/license.html)
- [GPLv3](https://www.gnu.org/licenses/gpl-3.0.html)
