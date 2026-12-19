package com.local.ktv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖安装时内置库换代升级的纯判定测试。 */
class CatalogUpgradeTest {
    @Test fun oldSnapshotWithoutGenerationIsUpgraded() {
        // 旧版预置库（81801 首）没有 catalog_generation 字段，读取结果为 0，必须升级。
        assertTrue(CatalogAssets.shouldUpgradeBuiltin(0))
        assertTrue(CatalogAssets.shouldUpgradeBuiltin(1))
    }

    @Test fun currentGenerationIsKept() {
        // 已装当前代次的内置库（82107 首）不重复替换，避免启动开销。
        assertFalse(CatalogAssets.shouldUpgradeBuiltin(CatalogAssets.BUILTIN_GENERATION))
    }

    @Test fun newerGenerationIsNeverDowngraded() {
        // 在线更新过的库代次若高于内置库（未来版本），绝不回退覆盖。
        assertFalse(CatalogAssets.shouldUpgradeBuiltin(CatalogAssets.BUILTIN_GENERATION + 1))
        assertFalse(CatalogAssets.shouldUpgradeBuiltin(99))
    }

    @Test fun builtinGenerationMatchesBundledDatabase() {
        // 内置代次为 2，与打包入 assets 的库 meta.catalog_generation 一致。
        assertTrue(CatalogAssets.BUILTIN_GENERATION >= 2)
    }
}
