package com.wupan.chromephoneext.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class PhoneToolbarPolicyTest {

    private interface FakeWidthConsumer {
        fun isVisible(): Boolean
        fun hasSpaceToShow(): Boolean
        fun updateVisibility(availableWidth: Int): Int
        fun updateVisibility(availableWidth: Int, widthSpec: Int, heightSpec: Int): Int
    }

    @Test
    fun detectsNarrowPhoneWidthsBelowTabletThreshold() {
        assertFalse(PhoneToolbarPolicy.isNarrowPhoneWidth(0f))
        assertFalse(PhoneToolbarPolicy.isNarrowPhoneWidth(-10f))
        assertTrue(PhoneToolbarPolicy.isNarrowPhoneWidth(360f))
        assertTrue(PhoneToolbarPolicy.isNarrowPhoneWidth(392.7f))
        assertTrue(PhoneToolbarPolicy.isNarrowPhoneWidth(599.5f))
        assertFalse(PhoneToolbarPolicy.isNarrowPhoneWidth(600f))
        assertFalse(PhoneToolbarPolicy.isNarrowPhoneWidth(840f))
    }

    @Test
    fun capsLocationBarMinimumWidthInPixels() {
        // 120dp at 3.0 density = 360px
        assertEquals(360, PhoneToolbarPolicy.computeCappedLocationBarWidthPx(availableWidthPx = 900, density = 3.0f))
        // When available width is smaller than the cap, preserve available width
        assertEquals(200, PhoneToolbarPolicy.computeCappedLocationBarWidthPx(availableWidthPx = 200, density = 3.0f))
        assertEquals(0, PhoneToolbarPolicy.computeCappedLocationBarWidthPx(availableWidthPx = 0, density = 3.0f))
    }

    @Test
    fun classifiesFullToolbarTabletConsumerLayoutForPhoneNativeStyle() {
        val descriptors = listOf(
            ConsumerSlotDescriptor(index = 0, referencesHomeButton = true), // HOME
            ConsumerSlotDescriptor(index = 1), // BACK
            ConsumerSlotDescriptor(index = 2), // FORWARD
            ConsumerSlotDescriptor(index = 3), // RELOAD
            ConsumerSlotDescriptor(index = 4, isSimpleToolbarTabletInner = true, booleanFieldCount = 1), // LOCATION_BAR_MINIMUM
            ConsumerSlotDescriptor(index = 7), // OMNIBOX_BOOKMARK
            ConsumerSlotDescriptor(index = 10), // OMNIBOX_MIC
            ConsumerSlotDescriptor(index = 12, isSimpleToolbarTabletInner = true, booleanFieldCount = 1), // ADAPTIVE_BUTTON (+)
            ConsumerSlotDescriptor(index = 13), // INCOGNITO_INDICATOR
            ConsumerSlotDescriptor(index = 14, isExtensionsCoordinatorInner = true, booleanFieldCount = 1), // POPPED_EXTENSION_ACTION
            ConsumerSlotDescriptor(index = 15, isExtensionsCoordinatorInner = true, booleanFieldCount = 0), // EXTENSIONS_MENU_BUTTON
            ConsumerSlotDescriptor(index = 16, isExtensionsCoordinatorInner = true, booleanFieldCount = 1), // EXTENSION_ACTION_LIST
            ConsumerSlotDescriptor(index = 17, referencesTabSwitcher = true), // TAB_SWITCHER
            ConsumerSlotDescriptor(index = 18, referencesMenuButton = true), // MENU
            ConsumerSlotDescriptor(index = 19, holdsToolbarLayout = true, booleanFieldCount = 1), // PADDING
            ConsumerSlotDescriptor(index = 20), // SIGNIN_BUTTON
            ConsumerSlotDescriptor(index = 21, isExtensionsCoordinatorInner = true, booleanFieldCount = 1), // EXTENSIONS_REQUEST_ACCESS
            ConsumerSlotDescriptor(index = 22, isSimpleToolbarTabletInner = true, booleanFieldCount = 0), // GLIC_ICON
            ConsumerSlotDescriptor(index = 24, isSimpleToolbarTabletInner = true, booleanFieldCount = 1), // AI_OVERLAY_MIC
            ConsumerSlotDescriptor(index = 25), // DOWNLOAD_BUTTON
            ConsumerSlotDescriptor(index = 26, isSimpleToolbarTabletInner = true, booleanFieldCount = 1), // TTC_BUTTON
        )

        val actions = PhoneToolbarPolicy.classifyConsumerSlots(descriptors)

        // Core phone-native layout: [Home] [URL] [+] [Tabs] [Menu] + padding + popped extension action
        assertEquals(ConsumerSlotAction.KEEP, actions[0])
        assertEquals(ConsumerSlotAction.CAP_LOCATION_BAR_MIN, actions[4])
        assertEquals(ConsumerSlotAction.KEEP, actions[12])
        assertEquals(ConsumerSlotAction.KEEP, actions[14])
        assertEquals(ConsumerSlotAction.KEEP, actions[17])
        assertEquals(ConsumerSlotAction.KEEP, actions[18])
        assertEquals(ConsumerSlotAction.KEEP, actions[19])

        // Extensions menu & action list receive width=0 so they stay hidden normally while still
        // letting 3-dot -> Extensions Menu and popped-out extension popups render cleanly.
        assertEquals(ConsumerSlotAction.PASS_ZERO_KEEP_RESULT, actions[15])
        assertEquals(ConsumerSlotAction.PASS_ZERO_KEEP_RESULT, actions[16])

        // All tablet-only clutter is suppressed on narrow phone screens.
        listOf(1, 2, 3, 7, 10, 13, 20, 21, 22, 24, 25, 26).forEach { suppressedIndex ->
            assertEquals("Expected slot $suppressedIndex to be SUPPRESS", ConsumerSlotAction.SUPPRESS, actions[suppressedIndex])
        }
    }

    @Test
    fun consumerProxyBehaviorMatchesNarrowAndWideModesAndUnwrapsCleanly() {
        var narrow = true
        var lastPassedWidth = -1
        var menuOpen = false

        val fakeMenuConsumer = object : FakeWidthConsumer {
            override fun isVisible(): Boolean = true
            override fun hasSpaceToShow(): Boolean = lastPassedWidth >= 144
            override fun updateVisibility(availableWidth: Int): Int {
                lastPassedWidth = availableWidth
                return if (menuOpen || availableWidth >= 144) 144 else 0
            }

            override fun updateVisibility(availableWidth: Int, widthSpec: Int, heightSpec: Int): Int {
                return updateVisibility(availableWidth)
            }
        }

        val proxy = Proxy.newProxyInstance(
            FakeWidthConsumer::class.java.classLoader,
            arrayOf(FakeWidthConsumer::class.java),
            PhoneToolbarConsumerProxy(
                delegate = fakeMenuConsumer,
                action = ConsumerSlotAction.PASS_ZERO_KEEP_RESULT,
                isActiveNarrowPhone = { narrow },
                densityProvider = { 3.0f },
            ),
        ) as FakeWidthConsumer

        // Narrow mode with menu closed: passes 0 and consumes 0.
        assertEquals(0, proxy.updateVisibility(500, 0, 0))
        assertEquals(0, lastPassedWidth)
        assertFalse(proxy.hasSpaceToShow())

        // Narrow mode when user opens Extensions Menu from 3-dot menu: still passes 0 so pinned
        // icon isn't forced permanently, while returning 144px so the pending menu anchors cleanly.
        menuOpen = true
        assertEquals(144, proxy.updateVisibility(500, 0, 0))
        assertEquals(0, lastPassedWidth)

        // Wide/tablet mode: full passthrough.
        narrow = false
        menuOpen = false
        assertEquals(144, proxy.updateVisibility(500, 0, 0))
        assertEquals(500, lastPassedWidth)
        assertTrue(proxy.hasSpaceToShow())

        // Unwrap helper returns original delegate.
        assertSame(fakeMenuConsumer, PhoneToolbarConsumerProxy.unwrapProxy(proxy))
        assertTrue(PhoneToolbarConsumerProxy.isCurrentGenerationProxy(proxy))
    }

    @Test
    fun consumerProxyCapsLocationBarAndSuppressesBackButtonInNarrowMode() {
        var backPassedWidth = -1
        val fakeBack = object : FakeWidthConsumer {
            override fun isVisible(): Boolean = backPassedWidth >= 144
            override fun hasSpaceToShow(): Boolean = backPassedWidth >= 144
            override fun updateVisibility(availableWidth: Int): Int {
                backPassedWidth = availableWidth
                return minOf(availableWidth, 144)
            }

            override fun updateVisibility(availableWidth: Int, widthSpec: Int, heightSpec: Int): Int {
                return updateVisibility(availableWidth)
            }
        }
        val backProxy = Proxy.newProxyInstance(
            FakeWidthConsumer::class.java.classLoader,
            arrayOf(FakeWidthConsumer::class.java),
            PhoneToolbarConsumerProxy(
                delegate = fakeBack,
                action = ConsumerSlotAction.SUPPRESS,
                isActiveNarrowPhone = { true },
                densityProvider = { 3.0f },
            ),
        ) as FakeWidthConsumer

        assertEquals(0, backProxy.updateVisibility(600, 0, 0))
        assertEquals(0, backPassedWidth)
        assertFalse(backProxy.hasSpaceToShow())

        val fakeLocationBar = object : FakeWidthConsumer {
            override fun isVisible(): Boolean = true
            override fun hasSpaceToShow(): Boolean = true
            override fun updateVisibility(availableWidth: Int): Int = minOf(availableWidth, 600) // 200dp * 3
            override fun updateVisibility(availableWidth: Int, widthSpec: Int, heightSpec: Int): Int {
                return updateVisibility(availableWidth)
            }
        }
        val locationBarProxy = Proxy.newProxyInstance(
            FakeWidthConsumer::class.java.classLoader,
            arrayOf(FakeWidthConsumer::class.java),
            PhoneToolbarConsumerProxy(
                delegate = fakeLocationBar,
                action = ConsumerSlotAction.CAP_LOCATION_BAR_MIN,
                isActiveNarrowPhone = { true },
                densityProvider = { 3.0f },
            ),
        ) as FakeWidthConsumer

        // Capped from 200dp (600px) down to 120dp (360px) at density=3.0.
        assertEquals(360, locationBarProxy.updateVisibility(900, 0, 0))
    }
}
