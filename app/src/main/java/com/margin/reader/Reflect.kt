package com.margin.reader

import java.lang.reflect.InvocationTargetException

/**
 * Calls MuPDF methods by name. A few MuPDF Java calls change names between versions
 * (wasRepaired, toStructuredText, findPage ...). Looking them up at run time means a mismatch
 * shows up in the Open log instead of breaking the build. Ported from the hybrid app's MarginEngine plugin.
 */
object Reflect {
	private fun box(c: Class<*>): Class<*> = when (c) {
		Integer.TYPE -> Integer::class.java
		java.lang.Float.TYPE -> java.lang.Float::class.java
		java.lang.Long.TYPE -> java.lang.Long::class.java
		java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
		java.lang.Double.TYPE -> java.lang.Double::class.java
		else -> c
	}

	fun call(o: Any, name: String, vararg args: Any?): Any? {
		for (m in o.javaClass.methods) {
			if (m.name != name || m.parameterTypes.size != args.size) continue
			val pt = m.parameterTypes
			var ok = true
			for (i in args.indices) {
				val a = args[i]
				if (a != null && !box(pt[i]).isInstance(a)) { ok = false; break }
			}
			if (!ok) continue
			try {
				return m.invoke(o, *args)
			} catch (e: InvocationTargetException) {
				throw (e.cause ?: e)
			}
		}
		throw NoSuchMethodException(o.javaClass.simpleName + "." + name + "/" + args.size)
	}

	fun callOrNull(o: Any?, name: String, vararg args: Any?): Any? =
		if (o == null) null else try { call(o, name, *args) } catch (t: Throwable) { null }

	fun field(o: Any?, f: String): Any? =
		if (o == null) null else try { o.javaClass.getField(f).get(o) } catch (t: Throwable) { null }

	fun num(o: Any?): Float = (o as? Number)?.toFloat() ?: 0f

	/** True for MuPDF's "null" PDF objects (and for Kotlin null). */
	fun isNull(o: Any?): Boolean = o == null || callOrNull(o, "isNull") == true
}
