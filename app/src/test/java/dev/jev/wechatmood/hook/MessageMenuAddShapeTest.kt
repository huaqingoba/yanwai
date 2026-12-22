package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageMenuAddShapeTest {
    private class Item
    private class Drawable
    private class FakeMenu {
        fun add(id: Int, title: CharSequence, icon: Drawable): Item = Item()
        fun add(group: Int, id: Int, order: Int, title: CharSequence): Item = Item()
        fun add(id: Int, title: CharSequence, icon: String): Item = Item()
    }

    @Test fun `accepts the WeChat icon overload and standard Menu add while rejecting unrelated methods`() {
        val methods = FakeMenu::class.java.methods.filter { it.name == "add" }
        val itemType = Item::class.java
        val drawableType = Drawable::class.java
        val intType = requireNotNull(Int::class.javaPrimitiveType)
        assertEquals(MessageMenuAddShape.ICON_ARGUMENT, messageMenuAddShape(methods.single { method ->
            method.parameterTypes.contentEquals(arrayOf(intType, CharSequence::class.java, drawableType))
        }, itemType, drawableType))
        assertEquals(MessageMenuAddShape.STANDARD_MENU, messageMenuAddShape(methods.single { method ->
            method.parameterTypes.contentEquals(arrayOf(intType, intType, intType, CharSequence::class.java))
        }, itemType, drawableType))
        assertNull(messageMenuAddShape(methods.single { method ->
            method.parameterTypes.contentEquals(arrayOf(intType, CharSequence::class.java, String::class.java))
        }, itemType, drawableType))
    }
}
