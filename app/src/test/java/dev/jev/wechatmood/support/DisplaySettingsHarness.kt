@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.support

import dev.jev.wechatmood.core.CardOpacity
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode

/** Executes the production display-page binder and its actual listeners against semantic controls. */
class DisplaySettingsHarness(private val binder: String = "bindDisplaySettings", initialValues: Map<String, Any?> = emptyMap()) {
    private val loader = object : ClassLoader(javaClass.classLoader) {
        private val mapped = mapOf(
            "android/content/Context" to DisplayContext::class.java,
            "androidx/appcompat/app/AppCompatActivity" to DisplayContext::class.java,
            "android/content/SharedPreferences" to DisplayPreferences::class.java,
            "android/content/SharedPreferences\$Editor" to DisplayPreferences.Editor::class.java,
            "android/view/View" to DisplayNode::class.java,
            "android/widget/TextView" to DisplayText::class.java,
            "android/widget/SeekBar" to DisplaySlider::class.java,
            "android/widget/SeekBar\$OnSeekBarChangeListener" to DisplaySlider.Listener::class.java,
            "android/widget/AdapterView" to DisplayAdapter::class.java,
            "android/widget/AdapterView\$OnItemClickListener" to DisplayDropdown.Listener::class.java,
            "android/widget/CompoundButton" to DisplayCompound::class.java,
            "android/widget/CompoundButton\$OnCheckedChangeListener" to DisplayCompound.Listener::class.java,
            "android/widget/Toast" to DisplayToast::class.java,
            "com/google/android/material/textfield/MaterialAutoCompleteTextView" to DisplayDropdown::class.java,
            "com/google/android/material/materialswitch/MaterialSwitch" to DisplaySwitch::class.java,
            "androidx/core/view/ViewCompat" to DisplayCompat::class.java,
            "dev/jev/wechatmood/databinding/ActivityMainBinding" to DisplayBinding::class.java,
            "dev/jev/wechatmood/core/SettingsProvider" to DisplayProvider::class.java,
            "dev/jev/wechatmood/core/SettingsProvider\$Companion" to DisplayProvider.Companion::class.java,
            "dev/jev/wechatmood/core/ModulePrefs" to DisplayModule::class.java,
            "dev/jev/wechatmood/ui/SettingsStatus" to DisplayStatus::class.java,
        ).mapValues { it.value.name.replace('.', '/') }
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (name != ACTIVITY && !name.startsWith("$ACTIVITY\$$binder")) return super.loadClass(name, resolve)
            val result = findLoadedClass(name) ?: run {
                val reader = ClassReader(requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")))
                val writer = ClassWriter(0)
                val remapper = ClassRemapper(writer, object : Remapper() {
                    override fun map(internalName: String) = mapped[internalName] ?: internalName
                })
                if (name == ACTIVITY) {
                    val node = ClassNode()
                    reader.accept(node, 0)
                    // Keep the entire binder and every compiler-generated callback, not Activity startup.
                    node.methods.removeAll { !it.name.startsWith(binder) && !it.name.startsWith("access\$$binder") }
                    node.fields.removeAll { it.name !in setOf("binding", "opacityEdit", "syncingSwitches") }
                    node.interfaces.clear(); node.attrs?.clear()
                    node.visibleAnnotations?.clear(); node.invisibleAnnotations?.clear()
                    node.accept(remapper)
                    val constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
                    constructor.visitCode()
                    constructor.visitVarInsn(Opcodes.ALOAD, 0)
                    constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, DisplayContext::class.java.name.replace('.', '/'), "<init>", "()V", false)
                    constructor.visitInsn(Opcodes.RETURN)
                    constructor.visitMaxs(1, 1); constructor.visitEnd()
                } else reader.accept(remapper, 0)
                val bytes = writer.toByteArray()
                defineClass(name, bytes, 0, bytes.size)
            }
            if (resolve) resolveClass(result)
            result
        }
    }
    private val type = loader.loadClass(ACTIVITY)
    val activity = type.getConstructor().newInstance() as DisplayContext
    val binding = DisplayBinding()
    val writes get() = activity.writes
    val values get() = activity.values

    init {
        activity.values.putAll(initialValues)
        type.getDeclaredField("binding").apply { isAccessible = true }.set(activity, binding)
        type.getDeclaredMethod(binder).apply { isAccessible = true }.invoke(activity)
    }
    companion object { private const val ACTIVITY = "dev.jev.wechatmood.MainActivity" }
}

interface DisplayPreferences {
    val all: Map<String, *>
    fun getBoolean(key: String, fallback: Boolean): Boolean
    interface Editor {
        fun putInt(key: String, value: Int): Editor
        fun putString(key: String, value: String?): Editor
        fun putBoolean(key: String, value: Boolean): Editor
    }
}
open class DisplayContext {
    val values = mutableMapOf<String, Any?>()
    val writes = mutableListOf<Map<String, Any?>>()
    var writable = true
    private val prefs = object : DisplayPreferences {
        override val all get() = values.toMap()
        override fun getBoolean(key: String, fallback: Boolean) = values[key] as? Boolean ?: fallback
    }
    fun getSharedPreferences(file: String, mode: Int): DisplayPreferences = prefs
}
open class DisplayNode { var stateDescription: CharSequence = ""; var invalidations = 0; fun invalidate() { invalidations++ } }
open class DisplayText : DisplayNode() { var text: CharSequence = "" }
class DisplayAdapter
class DisplayDropdown : DisplayText() {
    fun interface Listener { fun onItemClick(parent: DisplayAdapter?, view: DisplayNode?, position: Int, id: Long) }
    var options = emptyList<String>()
    private var listener: Listener? = null
    fun setSimpleItems(values: Array<String>) { options = values.toList() }
    fun setOnItemClickListener(value: Listener) { listener = value }
    fun setText(value: CharSequence, filter: Boolean) { text = value }
    fun choose(position: Int) { text = options[position]; checkNotNull(listener).onItemClick(null, null, position, position.toLong()) }
}
class DisplaySlider : DisplayNode() {
    interface Listener {
        fun onProgressChanged(slider: DisplaySlider, progress: Int, fromUser: Boolean)
        fun onStartTrackingTouch(slider: DisplaySlider)
        fun onStopTrackingTouch(slider: DisplaySlider)
    }
    var min = 0; var max = 100; var keyProgressIncrement = 10
    private var listener: Listener? = null
    var progress = CardOpacity.DEFAULT
        set(value) { if (field != value) { field = value; listener?.onProgressChanged(this, value, false) } }
    fun setOnSeekBarChangeListener(value: Listener) { listener = value }
    fun keyStep(direction: Int) { userProgress((progress + direction * keyProgressIncrement).coerceIn(min, max)) }
    fun userProgress(value: Int) { progress = value; checkNotNull(listener).onProgressChanged(this, value, true) }
    fun startDrag() { checkNotNull(listener).onStartTrackingTouch(this) }
    fun finishDrag() { checkNotNull(listener).onStopTrackingTouch(this) }
}
open class DisplayCompound : DisplayNode() {
    fun interface Listener { fun onCheckedChanged(button: DisplayCompound, checked: Boolean) }
    var isChecked = false
        set(value) { if (field != value) { field = value; listener?.onCheckedChanged(this, value) } }
    private var listener: Listener? = null
    fun setOnCheckedChangeListener(value: Listener) { listener = value }
}
class DisplaySwitch : DisplayCompound()
class DisplayBinding {
    @JvmField val analysisMediaEnabled = DisplaySwitch()
    @JvmField val cardOpacity = DisplaySlider()
    @JvmField val cardOpacityValue = DisplayText()
    @JvmField val cardOpacityStatus = DisplayText()
    @JvmField val cardPalette = DisplayDropdown()
    @JvmField val cardPaletteStatus = DisplayText()
    @JvmField val knowledgeMode = DisplayDropdown()
    @JvmField val showIntent = DisplaySwitch()
    @JvmField val showConcern = DisplaySwitch()
    @JvmField val showTone = DisplaySwitch()
    @JvmField val cardDisplayStatus = DisplayText()
}
class DisplayProvider {
    companion object {
        fun save(context: DisplayContext, edit: (DisplayPreferences.Editor) -> Unit): Boolean {
            val pending = mutableMapOf<String, Any?>()
            edit(object : DisplayPreferences.Editor {
                override fun putInt(key: String, value: Int) = apply { pending[key] = value }
                override fun putString(key: String, value: String?) = apply { pending[key] = value }
                override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            })
            if (!context.writable) return false
            context.values.putAll(pending); context.writes += pending
            return true
        }
    }
}
object DisplayModule { fun reload(force: Boolean) {} }
object DisplayStatus { fun show(view: DisplayText, text: String, color: Int) { view.text = text } }
object DisplayCompat { @JvmStatic fun setStateDescription(view: DisplayNode, value: CharSequence) { view.stateDescription = value } }
class DisplayToast { fun show() {}; companion object { @JvmStatic fun makeText(context: DisplayContext, value: CharSequence, duration: Int) = DisplayToast() } }
