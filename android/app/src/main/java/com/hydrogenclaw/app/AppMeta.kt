package com.hydrogenclaw.app

/** 应用版本单一来源: 界面所有版本号都从这里取, 与 build.gradle.kts / pyproject.toml / hclaw.__version__ 同步维护. */
object AppMeta {
    const val VERSION = "0.25.10"
    const val NAME = "氢Claw v$VERSION"
}

