package com.elianfabian.lapisbt_rpc

import com.elianfabian.lapisbt_rpc.serializer.LapisSerializer
import com.elianfabian.lapisbt_rpc.util.getRawClass
import java.lang.reflect.Type
import kotlin.reflect.KClass

/**
 * Strategy for selecting appropriate serializers for different types.
 *
 * Custom strategies can be implemented to support third-party types or specific
 * serialization formats (like JSON) by returning custom [LapisSerializer] instances.
 */
public interface LapisSerializationStrategy {

	/**
	 * Returns the serializer for the given class, or null to use the default serialization.
	 */
	public fun serializerForClass(type: KClass<*>): LapisSerializer<*>?

	/** Selects a serializer using the declared type, including type arguments such as `List<Move>`. */
	public fun serializerForType(type: Type): LapisSerializer<*>? = serializerForClass(type.getRawClass().kotlin)
}


internal fun LapisSerializationStrategy.withDefaultFallback(): LapisSerializationStrategy {
	val original = this
	return object : LapisSerializationStrategy {
		override fun serializerForClass(type: KClass<*>): LapisSerializer<*>? {
			if (original != DefaultSerializationStrategy) {
				return original.serializerForClass(type) ?: DefaultSerializationStrategy.serializerForClass(type)
			}
			return original.serializerForClass(type)
		}

		override fun serializerForType(type: Type): LapisSerializer<*>? =
			original.serializerForType(type) ?: serializerForClass(type.getRawClass().kotlin)
	}
}


internal object DefaultSerializationStrategy : LapisSerializationStrategy {
	override fun serializerForClass(type: KClass<*>): LapisSerializer<*>? {
		return when (type) {
			Unit::class -> UnitSerializer
			Nothing::class -> NullSerializer
			Boolean::class -> BooleanSerializer
			Byte::class -> ByteSerializer
			Int::class -> IntSerializer
			Short::class -> ShortSerializer
			Long::class -> LongSerializer
			Float::class -> FloatSerializer
			Double::class -> DoubleSerializer
			Char::class -> CharSerializer
			String::class -> StringSerializer
			BooleanArray::class -> BooleanArraySerializer
			ByteArray::class -> ByteArraySerializer
			ShortArray::class -> ShortArraySerializer
			IntArray::class -> IntArraySerializer
			LongArray::class -> LongArraySerializer
			FloatArray::class -> FloatArraySerializer
			DoubleArray::class -> DoubleArraySerializer
			CharArray::class -> CharArraySerializer

			UByte::class -> UByteSerializer
			UShort::class -> UShortSerializer
			UInt::class -> UIntSerializer
			ULong::class -> ULongSerializer

			@OptIn(ExperimentalUnsignedTypes::class)
			UByteArray::class,
				-> UByteArraySerializer
			@OptIn(ExperimentalUnsignedTypes::class)
			UShortArray::class,
				-> UShortArraySerializer
			@OptIn(ExperimentalUnsignedTypes::class)
			UIntArray::class,
				-> UIntArraySerializer
			@OptIn(ExperimentalUnsignedTypes::class)
			ULongArray::class,
				-> ULongArraySerializer
			else -> null
		}
	}
}
