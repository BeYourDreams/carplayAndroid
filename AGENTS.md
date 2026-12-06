# Project rules

- 发版版本号：任何要触发新 GitHub Release 的改动，先同步递增 `receiver/app/build.gradle` 与 `sender/app/build.gradle` 的 `versionCode`/`versionName`（两端保持一致）。CI 按 receiver 的 `versionName` 生成 tag `v${versionName}`；版本号不变会覆盖同名 release，不会新建。
