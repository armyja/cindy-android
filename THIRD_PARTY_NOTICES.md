# 第三方组件

Cindy Lite 参考 [Cindy](https://github.com/makecindy/cindy) 的公开协议实现互通。下表列出 Android 项目的直接依赖、部分随包分发的组件和 AgentNet 的 Rust 依赖。除单独标注外，均采用 [Apache License 2.0](LICENSE)。

## 应用

| 组件 | 版本 |
| --- | --- |
| [AndroidX Compose](https://github.com/androidx/androidx/tree/androidx-main/compose) | [BOM](https://developer.android.com/develop/ui/compose/bom) 2025.05.01，Material 3 1.3.2，Material Icons Extended 1.7.8，UI 和 UI Tooling Preview 1.8.2 |
| [AndroidX Activity Compose](https://github.com/androidx/androidx/tree/androidx-main/activity) | 1.10.1 |
| [AndroidX ExifInterface](https://github.com/androidx/androidx/tree/androidx-main/exifinterface) | 1.4.2 |
| [AndroidX Graphics Path](https://github.com/androidx/androidx/tree/androidx-main/graphics/graphics-path) | 1.0.1 |
| [AndroidX Lifecycle](https://github.com/androidx/androidx/tree/androidx-main/lifecycle) 的 Runtime Compose 和 ViewModel Compose | 2.9.0 |
| [Kotlin 标准库](https://github.com/JetBrains/kotlin) | 2.1.21 |
| [kotlinx-coroutines-android](https://github.com/Kotlin/kotlinx.coroutines) | 1.10.2 |
| [OkHttp](https://github.com/square/okhttp) | 4.12.0 |
| [ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded) | 4.3.0 |
| [ZXing Core](https://github.com/zxing/zxing) | 3.5.3 |

OkHttp 随包分发的 `publicsuffixes.gz` 来源于 [Public Suffix List](https://publicsuffix.org/list/public_suffix_list.dat)，采用 [Mozilla Public License 2.0](https://mozilla.org/MPL/2.0/)。原始声明保留在 APK 的 `okhttp3/internal/publicsuffix/NOTICE`。

## 品牌标识

群聊三张预设头像使用 Cindy 官方移动端的 [cindy.webp、dash.webp 和 lizi.webp](https://github.com/makecindy/cindy/tree/993ca27bf86323327936e778c090e55b3abcb43b/apps/mobile/assets/bot-presets)。原文件未修改，资源名增加 `avatar_preset_` 前缀。上游署名见 [NOTICE](NOTICE)。

模型选择、用量和「关于」界面的品牌标识来自 [Lobe Icons](https://github.com/lobehub/lobe-icons/tree/979a584b5e04a0354532c3ec296092ce57d9a9c9)，采用 [MIT 许可](https://github.com/lobehub/lobe-icons/blob/979a584b5e04a0354532c3ec296092ce57d9a9c9/LICENSE)。

- `res/drawable/provider_*.xml` 由 [@lobehub/icons-static-svg 1.107.0](https://www.npmjs.com/package/@lobehub/icons-static-svg/v/1.107.0) 的 SVG 转换为 Android 矢量资源，原文件名见各 XML 文件开头。根据浅色和深色背景调整单色标识的颜色，渐变坐标适配 Android 视口。
- `provider_antigravity.png` 使用同一版本仓库中的 [Antigravity 彩色 PNG](https://github.com/lobehub/lobe-icons/blob/979a584b5e04a0354532c3ec296092ce57d9a9c9/packages/static-png/light/antigravity-color.png)，保留原图的渐变和蒙版效果。

品牌名称和商标归各自权利人所有。标识用于辨识供应商和指向本项目的 GitHub 仓库，不代表任何品牌对 Cindy Lite 的认可或授权。

```text
MIT License

Copyright (c) 2023 LobeHub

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

## 构建和测试

| 组件 | 版本 | 许可 |
| --- | --- | --- |
| [Gradle Wrapper](https://github.com/gradle/gradle/tree/v8.11.1) 的启动脚本和 JAR | 8.11.1 | Apache-2.0 |
| [Android Gradle Plugin](https://android.googlesource.com/platform/tools/base/+/mirror-goog-studio-main/build-system/) | 8.9.2 | Apache-2.0 |
| [Kotlin Android 和 Compose 编译器插件](https://github.com/JetBrains/kotlin) | 2.1.21 | Apache-2.0 |
| [JUnit](https://github.com/junit-team/junit4) | 4.13.2 | [EPL-1.0](https://www.eclipse.org/legal/epl-v10.html) |
| [JSON-java](https://github.com/stleary/JSON-java/tree/20240303) | 20240303 | [公有领域声明](https://github.com/stleary/JSON-java/blob/20240303/LICENSE) |
| [MockWebServer](https://github.com/square/okhttp) | 4.12.0 | Apache-2.0 |
| [kotlinx-coroutines-test](https://github.com/Kotlin/kotlinx.coroutines) | 1.10.2 | Apache-2.0 |
| [actions/checkout](https://github.com/actions/checkout/tree/v7.0.1) | 7.0.1 | MIT |
| [actions/setup-java](https://github.com/actions/setup-java/tree/v6.3.0) | 6.3.0 | MIT |

构建和测试工具不会随应用分发。运行 `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` 可查看发布版的 Gradle 依赖树。

## AgentNet

`liblite_agentnet.so` 使用 [cindy-agent-net-native](https://github.com/makecindy/cindy/tree/993ca27bf86323327936e778c090e55b3abcb43b/packages/agent-net-native) 和 [agent-net-core](https://github.com/makecindy/cindy/tree/993ca27bf86323327936e778c090e55b3abcb43b/packages/agent-net-core) 两个 Apache-2.0 库。上游版本固定为 [`993ca27bf86323327936e778c090e55b3abcb43b`](https://github.com/makecindy/cindy/commit/993ca27bf86323327936e778c090e55b3abcb43b)。

构建脚本按 [SHA-256 清单](scripts/agentnet-sources.sha256) 校验下载的文件，并按 [Cargo.lock](https://github.com/makecindy/cindy/blob/993ca27bf86323327936e778c090e55b3abcb43b/packages/agent-net-native/Cargo.lock) 解析依赖。Cindy Lite 自行实现 Android JNI 接口。

下表对应 Rust 1.96.0 和 `aarch64-linux-android`。可选 Apache-2.0 或 MIT 的组件采用 Apache-2.0，memchr 采用 MIT。另含 [Rust 标准库](https://github.com/rust-lang/rust/tree/1.96.0/library)，版权归 Rust 项目贡献者所有，Unicode 数据采用 Unicode-3.0。

| Rust 组件及来源 | 上游许可 | 用途 |
| --- | --- | --- |
| [base64 0.22.1](https://crates.io/crates/base64/0.22.1) | MIT OR Apache-2.0 | 直接依赖 |
| [cfg-if 1.0.5](https://crates.io/crates/cfg-if/1.0.5) | MIT OR Apache-2.0 | 间接依赖 |
| [curve25519-dalek 5.0.0](https://crates.io/crates/curve25519-dalek/5.0.0) | BSD-3-Clause | 间接依赖 |
| [getrandom 0.2.17](https://crates.io/crates/getrandom/0.2.17) | MIT OR Apache-2.0 | 间接依赖 |
| [itoa 1.0.18](https://crates.io/crates/itoa/1.0.18) | MIT OR Apache-2.0 | 间接依赖 |
| [libc 0.2.191](https://crates.io/crates/libc/0.2.191) | MIT OR Apache-2.0 | 间接依赖 |
| [memchr 2.8.3](https://crates.io/crates/memchr/2.8.3) | Unlicense OR MIT | 间接依赖 |
| [rand_core 0.10.1](https://crates.io/crates/rand_core/0.10.1) | MIT OR Apache-2.0 | 间接依赖 |
| [ring 0.17.14](https://crates.io/crates/ring/0.17.14) | Apache-2.0 AND ISC | 直接依赖 |
| [serde_core 1.0.229](https://crates.io/crates/serde_core/1.0.229) | MIT OR Apache-2.0 | 间接依赖 |
| [serde_json 1.0.154](https://crates.io/crates/serde_json/1.0.154) | MIT OR Apache-2.0 | 直接依赖 |
| [subtle 2.6.1](https://crates.io/crates/subtle/2.6.1) | BSD-3-Clause | 间接依赖 |
| [untrusted 0.9.0](https://crates.io/crates/untrusted/0.9.0) | ISC | 间接依赖 |
| [x25519-dalek 3.0.0](https://crates.io/crates/x25519-dalek/3.0.0) | BSD-3-Clause | 直接依赖 |
| [zeroize 1.9.1](https://crates.io/crates/zeroize/1.9.1) | Apache-2.0 OR MIT | 直接依赖 |
| [zmij 1.0.23](https://crates.io/crates/zmij/1.0.23) | MIT | 间接依赖 |
| [cc 1.11.1](https://crates.io/crates/cc/1.11.1) | MIT OR Apache-2.0 | 仅构建 |
| [find-msvc-tools 0.1.15](https://crates.io/crates/find-msvc-tools/0.1.15) | MIT OR Apache-2.0 | 仅构建 |
| [rustc_version 0.4.1](https://crates.io/crates/rustc_version/0.4.1) | MIT OR Apache-2.0 | 仅构建 |
| [semver 1.0.28](https://crates.io/crates/semver/1.0.28) | MIT OR Apache-2.0 | 仅构建 |
| [shlex 2.0.1](https://crates.io/crates/shlex/2.0.1) | MIT OR Apache-2.0 | 仅构建 |

## 随附的许可文本

Apache-2.0 全文见 [LICENSE](LICENSE)，Cindy 版权声明见 [NOTICE](NOTICE)。下列文本取自对应版本发布包。ring 使用了 BoringSSL、fiat-crypto 和 once_cell 的代码，其中 Apache-2.0 部分适用同一份 LICENSE。

### ring · ISC

```text
Copyright (c) 2014, Google Inc.
Copyright (c) 2014, Intel Corporation.
Copyright (c) 2015, Google Inc.
Copyright (c) 2019, Google Inc.
Copyright 2015 Brian Smith.
Copyright 2015-2016 Brian Smith.
Copyright 2015-2017 Brian Smith.
Copyright 2015-2019 Brian Smith.
Copyright 2015-2021 Brian Smith.
Copyright 2015-2022 Brian Smith.
Copyright 2015-2023 Brian Smith.
Copyright 2015-2024 Brian Smith.
Copyright 2016 Brian Smith.
Copyright 2016 David Judd.
Copyright 2016 Simon Sapin.
Copyright 2016-2017 Brian Smith.
Copyright 2016-2019 Brian Smith.
Copyright 2016-2021 Brian Smith.
Copyright 2016-2023 Brian Smith.
Copyright 2016-2024 Brian Smith.
Copyright 2016-2025 Brian Smith.
Copyright 2017 Brian Smith.
Copyright 2017-2023 Brian Smith.
Copyright 2017-2025 Brian Smith.
Copyright 2018 Brian Smith.
Copyright 2018 Trent Clarke.
Copyright 2018-2024 Brian Smith.
Copyright 2018-2025 Brian Smith.
Copyright 2019-2024 Brian Smith.
Copyright 2019-2025 Brian Smith.
Copyright 2021 Brian Smith.
Copyright 2022 Brian Smith.
Copyright 2023 Brian Smith.
Copyright 2024 Brian Smith.
Copyright 2024-2025 Brian Smith.
Copyright 2025 Brian Smith.
Portions Copyright (c) 2014, 2015, Google Inc.
Portions Copyright (c) 2014, Google Inc.
Portions Copyright (c) 2016, Google Inc.
Portions Copyright 2020-2024 Brian Smith.
Copyright 2015-2025 Brian Smith.

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY
SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION
OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN
CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
```

### ring · fiat-crypto

```text
The Apache License, Version 2.0 (Apache-2.0)

Copyright 2015-2020 the fiat-crypto authors (see the AUTHORS file)

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

### untrusted · LICENSE.txt

```text
// Copyright 2015-2016 Brian Smith.
//
// Permission to use, copy, modify, and/or distribute this software for any
// purpose with or without fee is hereby granted, provided that the above
// copyright notice and this permission notice appear in all copies.
//
// THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHORS DISCLAIM ALL WARRANTIES
// WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
// MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHORS BE LIABLE FOR
// ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
// WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
// ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
// OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
```

### curve25519-dalek · LICENSE

```text
Copyright (c) 2016-2021 isis agora lovecruft. All rights reserved.
Copyright (c) 2016-2021 Henry de Valence. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

1. Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS
IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED
TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A
PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED
TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR
PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### x25519-dalek · LICENSE

```text
Copyright (c) 2017-2021 isis agora lovecruft. All rights reserved.
Copyright (c) 2019-2021 DebugSteven. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

1. Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS
IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED
TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A
PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED
TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR
PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### subtle · LICENSE

```text
Copyright (c) 2016-2017 Isis Agora Lovecruft, Henry de Valence. All rights reserved.
Copyright (c) 2016-2024 Isis Agora Lovecruft. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

1. Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS
IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED
TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A
PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED
TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR
PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### memchr · LICENSE-MIT

```text
The MIT License (MIT)

Copyright (c) 2015 Andrew Gallant

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

### zmij · LICENSE-MIT

```text
Permission is hereby granted, free of charge, to any
person obtaining a copy of this software and associated
documentation files (the "Software"), to deal in the
Software without restriction, including without
limitation the rights to use, copy, modify, merge,
publish, distribute, sublicense, and/or sell copies of
the Software, and to permit persons to whom the Software
is furnished to do so, subject to the following
conditions:

The above copyright notice and this permission notice
shall be included in all copies or substantial portions
of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF
ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED
TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A
PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT
SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR
IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
```

### rand_core · COPYRIGHT

```text
Copyrights in the Rand project are retained by their contributors. No
copyright assignment is required to contribute to the Rand project.

For full authorship information, see the version control history.

Except as otherwise noted (below and/or in individual files), Rand is
licensed under the Apache License, Version 2.0 <LICENSE-APACHE> or
<http://www.apache.org/licenses/LICENSE-2.0> or the MIT license
<LICENSE-MIT> or <http://opensource.org/licenses/MIT>, at your option.
```

### Rust 标准库 · Unicode 数据

```text
UNICODE LICENSE V3

COPYRIGHT AND PERMISSION NOTICE

Copyright © 1991-2024 Unicode, Inc.

NOTICE TO USER: Carefully read the following legal agreement. BY
DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.

Permission is hereby granted, free of charge, to any person obtaining a
copy of data files and any associated documentation (the "Data Files") or
software and any associated documentation (the "Software") to deal in the
Data Files or Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, and/or sell
copies of the Data Files or Software, and to permit persons to whom the
Data Files or Software are furnished to do so, provided that either (a)
this copyright and permission notice appear with all copies of the Data
Files or Software, or (b) this copyright and permission notice appear in
associated Documentation.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS.

IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE
BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR CONSEQUENTIAL DAMAGES,
OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THE DATA
FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.
```
