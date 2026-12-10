package io.github.shuora.mybatissqlformatter.platform

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Base class for every headless platform test. Its companion initializer runs before
 * [BasePlatformTestCase.setUp] and installs [TestPlatformWorkarounds], so the Ultimate-only benign
 * bundled-plugin ERROR does not abort the first test's application startup.
 */
abstract class MybatisPlatformTestBase : BasePlatformTestCase() {
    companion object {
        init {
            TestPlatformWorkarounds.installInternalJavaGroupTolerance()
        }
    }
}
