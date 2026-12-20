// Copyright 2026 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package dev.cel.extensions;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.util.Arrays.stream;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableBiMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Sets;
import com.google.common.primitives.Ints;
import com.google.common.primitives.Primitives;
import com.google.common.primitives.Shorts;
import com.google.common.primitives.SignedBytes;
import com.google.common.primitives.UnsignedLong;
import com.google.common.reflect.TypeToken;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.Immutable;
import dev.cel.checker.CelCheckerBuilder;
import dev.cel.common.exceptions.CelAttributeNotFoundException;
import dev.cel.common.exceptions.CelInvalidArgumentException;
import dev.cel.common.exceptions.CelNumericOverflowException;
import dev.cel.common.exceptions.CelRuntimeException;
import dev.cel.common.internal.ReflectionUtil;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.values.CelByteString;
import dev.cel.common.values.CelValue;
import dev.cel.common.values.CelValueConverter;
import dev.cel.common.values.CelValueProvider;
import dev.cel.common.values.NullValue;
import dev.cel.common.values.OpaqueValue;
import dev.cel.common.values.StructValue;
import dev.cel.compiler.CelCompilerLibrary;
import dev.cel.runtime.CelLiteRuntimeBuilder;
import dev.cel.runtime.CelLiteRuntimeLibrary;
import dev.cel.runtime.CelRuntimeBuilder;
import dev.cel.runtime.CelRuntimeLibrary;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import org.jspecify.annotations.Nullable;

/**
 * Extension for supporting native Java types (POJOs and enums) in CEL.
 *
 * <p>This allows seamless plugin and evaluation of message creations and field selections without
 * involving protobuf.
 */
@Immutable
public final class CelNativeTypesExtensions
    implements CelCompilerLibrary, CelRuntimeLibrary, CelLiteRuntimeLibrary {

  private final NativeTypeRegistry registry;

  // Set of all standard java.lang.Object method names.
  private static final ImmutableSet<String> OBJECT_METHOD_NAMES =
      stream(Object.class.getDeclaredMethods()).map(Method::getName).collect(toImmutableSet());

  private static final ImmutableMap<Class<?>, CelType> JAVA_TO_CEL_TYPE_MAP =
      ImmutableMap.<Class<?>, CelType>builder()
          .put(boolean.class, SimpleType.BOOL)
          .put(Boolean.class, SimpleType.BOOL)
          .put(String.class, SimpleType.STRING)
          .put(byte.class, SimpleType.INT)
          .put(Byte.class, SimpleType.INT)
          .put(short.class, SimpleType.INT)
          .put(Short.class, SimpleType.INT)
          .put(int.class, SimpleType.INT)
          .put(Integer.class, SimpleType.INT)
          .put(long.class, SimpleType.INT)
          .put(Long.class, SimpleType.INT)
          .put(UnsignedLong.class, SimpleType.UINT)
          .put(float.class, SimpleType.DOUBLE)
          .put(Float.class, SimpleType.DOUBLE)
          .put(double.class, SimpleType.DOUBLE)
          .put(Double.class, SimpleType.DOUBLE)
          .put(byte[].class, SimpleType.BYTES)
          .put(CelByteString.class, SimpleType.BYTES)
          .put(Duration.class, SimpleType.DURATION)
          .put(Instant.class, SimpleType.TIMESTAMP)
          .put(Object.class, SimpleType.DYN)
          .buildOrThrow();

  private static final Object NO_ZERO_VALUE = new Object();

  private static final ImmutableSet<CelKind> VALID_MAP_KEY_KINDS =
      Sets.immutableEnumSet(CelKind.BOOL, CelKind.INT, CelKind.UINT, CelKind.STRING, CelKind.DYN);

  private static final ImmutableMap<CelType, Object> SCALAR_ZERO_VALUES =
      ImmutableMap.<CelType, Object>builder()
          .put(SimpleType.BOOL, false)
          .put(SimpleType.INT, 0L)
          .put(SimpleType.UINT, UnsignedLong.ZERO)
          .put(SimpleType.DOUBLE, 0.0)
          .put(SimpleType.STRING, "")
          .put(SimpleType.BYTES, CelByteString.EMPTY)
          .put(SimpleType.DURATION, Duration.ZERO)
          .put(SimpleType.TIMESTAMP, Instant.EPOCH)
          .buildOrThrow();

  /** Builder for {@link CelNativeTypesExtensions}. */
  public static final class Builder {
    private final ImmutableSet.Builder<Class<?>> classes;
    private final ImmutableMap.Builder<Class<?>, ToIntFunction<Enum<?>>> enumValueExtractors;
    private final ImmutableMap.Builder<Class<?>, CustomScalar> customScalars;
    private final ImmutableSetMultimap.Builder<Class<?>, String> excludedProperties;
    private Predicate<Class<?>> typeExclusion;

    /** Registers Java POJO or enum classes for CEL type discovery and runtime conversion. */
    @CanIgnoreReturnValue
    public Builder addTypes(Class<?>... classes) {
      this.classes.add(classes);
      return this;
    }

    /** Registers a Java enum and a function mapping constants to their CEL int values. */
    @CanIgnoreReturnValue
    public <E extends Enum<E>> Builder addEnumValueExtractor(
        Class<E> enumClass, ToIntFunction<E> valueExtractor) {
      ToIntFunction<E> extractor = Preconditions.checkNotNull(valueExtractor);
      this.enumValueExtractors.put(
          enumClass, constant -> extractor.applyAsInt(enumClass.cast(constant)));
      this.classes.add(enumClass);
      return this;
    }

    /**
     * Maps the final class or enum {@code javaType} to the scalar or opaque {@code celType} without
     * scanning its properties, converting values with {@code toCel} and constructing them with
     * {@code fromCel}, which receives the unwrapped CEL value.
     */
    @CanIgnoreReturnValue
    public <T> Builder addCustomScalar(
        Class<T> javaType,
        CelType celType,
        Function<? super T, ?> toCel,
        Function<Object, ? extends T> fromCel) {
      Preconditions.checkArgument(
          (Modifier.isFinal(javaType.getModifiers()) || javaType.isEnum())
              && NativeTypeScanner.normalizeEnumClass(javaType) == javaType
              && !javaType.isPrimitive()
              && !NativeTypeScanner.isSupportedType(javaType)
              && !Collection.class.isAssignableFrom(javaType)
              && !CelValue.class.isAssignableFrom(javaType),
          "%s cannot be a custom scalar; it must be a final class or enum that is not a natively"
              + " supported type, collection, or CelValue.",
          javaType.getName());
      Preconditions.checkArgument(
          SCALAR_ZERO_VALUES.containsKey(Preconditions.checkNotNull(celType))
              || celType instanceof OpaqueType,
          "%s is not a scalar or opaque CEL type.",
          celType);
      Preconditions.checkNotNull(toCel);
      this.customScalars.put(
          javaType,
          new CustomScalar(
              celType,
              value -> toCel.apply(javaType.cast(value)),
              Preconditions.checkNotNull(fromCel)));
      return this;
    }

    /** Skips properties whose type references any of the exact classes {@code types}. */
    @CanIgnoreReturnValue
    public Builder excludeTypes(Class<?>... types) {
      return excludeTypePredicate(ImmutableSet.copyOf(types)::contains);
    }

    /**
     * Skips properties whose type references a class matching {@code predicate}, directly or as a
     * list, array, map or {@code Optional} element. Natively supported types and custom scalars are
     * never excluded.
     */
    @CanIgnoreReturnValue
    public Builder excludeTypePredicate(Predicate<Class<?>> predicate) {
      this.typeExclusion = typeExclusion.or(Preconditions.checkNotNull(predicate));
      return this;
    }

    /**
     * Skips the Java property {@code propertyName} of the registered or discovered {@code owner}.
     */
    @CanIgnoreReturnValue
    public Builder excludeProperty(Class<?> owner, String propertyName) {
      this.excludedProperties.put(owner, propertyName);
      return this;
    }

    /** Builds a {@link CelNativeTypesExtensions} instance from the registered types. */
    public CelNativeTypesExtensions build() {
      NativeTypeScanner scanner =
          new NativeTypeScanner(
              enumValueExtractors.buildOrThrow(),
              customScalars.buildOrThrow(),
              typeExclusion,
              excludedProperties.build());
      return new CelNativeTypesExtensions(new NativeTypeRegistry(scanner.scan(classes.build())));
    }

    Builder() {
      this.classes = ImmutableSet.builder();
      this.enumValueExtractors = ImmutableMap.builder();
      this.customScalars = ImmutableMap.builder();
      this.excludedProperties = ImmutableSetMultimap.builder();
      this.typeExclusion = type -> false;
    }
  }

  @VisibleForTesting
  NativeTypeRegistry getRegistry() {
    return registry;
  }

  @Override
  public void setRuntimeOptions(CelRuntimeBuilder runtimeBuilder) {
    runtimeBuilder.addValueProvider(registry);
    runtimeBuilder.setTypeProvider(registry);
  }

  @Override
  public void setRuntimeOptions(CelLiteRuntimeBuilder runtimeBuilder) {
    runtimeBuilder.addValueProvider(registry);
    runtimeBuilder.setTypeProvider(registry);
  }

  @Override
  public void setCheckerOptions(CelCheckerBuilder checkerBuilder) {
    checkerBuilder.setTypeProvider(registry);
  }

  /**
   * NativeTypeScanner scans registered Java classes to extract properties and compile accessors.
   */
  @VisibleForTesting
  static final class NativeTypeScanner {
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    private final ImmutableMap<Class<?>, ToIntFunction<Enum<?>>> enumValueExtractors;
    private final ImmutableMap<Class<?>, CustomScalar> customScalars;
    private final Predicate<Class<?>> typeExclusion;
    private final ImmutableSetMultimap<Class<?>, String> excludedProperties;

    private static final class ScanResult {
      private final ImmutableMap<String, Class<?>> classMap;
      private final ImmutableMap<String, CelType> typeMap;
      private final ImmutableMap<Class<?>, StructType> classToTypeMap;
      private final ImmutableMap<Class<?>, ImmutableMap<String, PropertyAccessor>> accessorMap;
      private final ImmutableMap<Class<?>, EnumMapping> enumMap;
      private final ImmutableMap<Class<?>, CustomScalar> customScalars;

      ScanResult(
          ImmutableMap<String, Class<?>> classMap,
          ImmutableMap<String, CelType> typeMap,
          ImmutableMap<Class<?>, StructType> classToTypeMap,
          ImmutableMap<Class<?>, ImmutableMap<String, PropertyAccessor>> accessorMap,
          ImmutableMap<Class<?>, EnumMapping> enumMap,
          ImmutableMap<Class<?>, CustomScalar> customScalars) {
        this.classMap = classMap;
        this.typeMap = typeMap;
        this.classToTypeMap = classToTypeMap;
        this.accessorMap = accessorMap;
        this.enumMap = enumMap;
        this.customScalars = customScalars;
      }
    }

    private ScanResult scan(ImmutableSet<Class<?>> classes) {
      for (Class<?> clazz : classes) {
        Class<?> normalized = normalizeEnumClass(clazz);
        Preconditions.checkArgument(
            !customScalars.containsKey(normalized) && !isExcludedType(normalized),
            "Registered class %s cannot also be excluded or a custom scalar.",
            clazz.getName());
      }
      ImmutableMap.Builder<String, Class<?>> classMapBuilder = ImmutableMap.builder();
      ImmutableMap.Builder<String, CelType> typeMapBuilder = ImmutableMap.builder();
      ImmutableMap.Builder<Class<?>, StructType> classToTypeMapBuilder = ImmutableMap.builder();
      ImmutableMap.Builder<Class<?>, ImmutableMap<String, PropertyAccessor>> accessorMapBuilder =
          ImmutableMap.builder();
      ImmutableMap.Builder<Class<?>, EnumMapping> enumMapBuilder = ImmutableMap.builder();

      Set<Class<?>> visited = new HashSet<>();
      Queue<Class<?>> queue = new ArrayDeque<>(classes);

      while (!queue.isEmpty()) {
        Class<?> clazz = normalizeEnumClass(queue.poll());
        if (shouldSkip(clazz, visited)) {
          continue;
        }
        visited.add(clazz);

        String typeName = getCelTypeName(clazz);
        if (clazz.isEnum()) {
          ToIntFunction<Enum<?>> valueExtractor = enumValueExtractors.get(clazz);
          Preconditions.checkArgument(
              valueExtractor != null,
              "Enum %s requires an explicit value extractor; register one via"
                  + " CelExtensions.nativeTypesBuilder().addEnumValueExtractor(...).",
              clazz.getName());
          EnumType enumType = scanEnum(clazz, typeName, valueExtractor, enumMapBuilder);
          typeMapBuilder.put(typeName, enumType);
          continue;
        }

        classMapBuilder.put(typeName, clazz);

        ImmutableMap<String, PropertyAccessor> accessors = scanProperties(clazz, queue);
        accessorMapBuilder.put(clazz, accessors);
      }

      ImmutableMap<String, Class<?>> classMap = classMapBuilder.buildOrThrow();
      ImmutableMap<Class<?>, ImmutableMap<String, PropertyAccessor>> accessorMap =
          accessorMapBuilder.buildOrThrow();
      for (Class<?> owner : excludedProperties.keySet()) {
        Preconditions.checkArgument(
            accessorMap.containsKey(owner),
            "excludeProperty owner %s is not a registered or discovered class.",
            owner.getName());
      }

      for (Map.Entry<String, Class<?>> entry : classMap.entrySet()) {
        String typeName = entry.getKey();
        Class<?> clazz = entry.getValue();

        StructType structType = createStructType(clazz, accessorMap.get(clazz), classMap);
        typeMapBuilder.put(typeName, structType);
        classToTypeMapBuilder.put(clazz, structType);
      }

      return new ScanResult(
          classMap,
          typeMapBuilder.buildOrThrow(),
          classToTypeMapBuilder.buildOrThrow(),
          accessorMap,
          enumMapBuilder.buildOrThrow(),
          customScalars);
    }

    private static Class<?> normalizeEnumClass(Class<?> clazz) {
      Class<?> superclass = clazz.getSuperclass();
      return superclass != null && superclass.isEnum() ? superclass : clazz;
    }

    private static EnumType scanEnum(
        Class<?> enumClass,
        String typeName,
        ToIntFunction<Enum<?>> valueExtractor,
        ImmutableMap.Builder<Class<?>, EnumMapping> enumMapBuilder) {
      ImmutableMap.Builder<String, Integer> nameToNumberBuilder = ImmutableMap.builder();
      Map<Long, Enum<?>> numberToConstant = new HashMap<>();
      long defaultValue = 0L;
      Object[] constants = Preconditions.checkNotNull(enumClass.getEnumConstants());
      for (int i = 0; i < constants.length; i++) {
        Enum<?> constant = (Enum<?>) constants[i];
        int number;
        try {
          number = valueExtractor.applyAsInt(constant);
        } catch (RuntimeException e) {
          throw new IllegalArgumentException(
              String.format(
                  "Failed to extract enum value for %s.%s", enumClass.getName(), constant.name()),
              e);
        }
        long longNumber = number;
        Enum<?> existing = numberToConstant.putIfAbsent(longNumber, constant);
        if (existing != null) {
          throw new IllegalArgumentException(
              String.format(
                  "Duplicate enum value %d for %s: %s and %s",
                  number, enumClass.getName(), existing.name(), constant.name()));
        }
        if (i == 0) {
          defaultValue = longNumber;
        }
        nameToNumberBuilder.put(constant.name(), number);
      }
      enumMapBuilder.put(
          enumClass, new EnumMapping(ImmutableBiMap.copyOf(numberToConstant), defaultValue));
      return EnumType.create(typeName, nameToNumberBuilder.buildOrThrow());
    }

    private boolean shouldSkip(Class<?> clazz, Set<Class<?>> visited) {
      return visited.contains(clazz)
          || clazz == Enum.class
          || clazz.isInterface()
          || clazz.isPrimitive()
          || Primitives.isWrapperType(clazz)
          || isSupportedType(clazz)
          || customScalars.containsKey(clazz);
    }

    private static boolean isSupportedType(Class<?> type) {
      return JAVA_TO_CEL_TYPE_MAP.containsKey(type)
          || type == Optional.class
          || List.class.isAssignableFrom(type)
          || Map.class.isAssignableFrom(type)
          || type.isArray();
    }

    private boolean isExcludedType(Class<?> type) {
      return !isSupportedType(type) && !customScalars.containsKey(type) && typeExclusion.test(type);
    }

    private StructType createStructType(
        Class<?> clazz,
        ImmutableMap<String, PropertyAccessor> accessors,
        ImmutableMap<String, Class<?>> classMap) {
      ImmutableMap.Builder<String, CelType> fieldTypesBuilder = ImmutableMap.builder();
      for (Map.Entry<String, PropertyAccessor> entry : accessors.entrySet()) {
        PropertyAccessor accessor = entry.getValue();
        try {
          fieldTypesBuilder.put(
              entry.getKey(),
              mapJavaTypeToCelType(accessor.targetType, accessor.genericTargetType, classMap));
        } catch (IllegalArgumentException e) {
          throw new IllegalArgumentException(
              "Unsupported type for property '" + entry.getKey() + "' in class " + clazz.getName(),
              e);
        }
      }
      ImmutableMap<String, CelType> fieldTypes = fieldTypesBuilder.buildOrThrow();
      return StructType.create(
          getCelTypeName(clazz),
          fieldTypes.keySet(),
          fieldName -> Optional.ofNullable(fieldTypes.get(fieldName)));
    }

    private CelType mapJavaTypeToCelType(
        Class<?> type, Type genericType, ImmutableMap<String, Class<?>> classMap) {

      CelType celType = JAVA_TO_CEL_TYPE_MAP.get(type);
      if (celType != null) {
        return celType;
      }

      CustomScalar customScalar = customScalars.get(type);
      if (customScalar != null) {
        return customScalar.celType;
      }

      if (type.isEnum()) {
        return SimpleType.INT;
      }

      if (type.isArray()) {
        TypeToken<?> token = TypeToken.of(genericType);
        TypeToken<?> componentToken =
            Preconditions.checkNotNull(
                token.getComponentType(), "Array component type cannot be null");
        return ListType.create(
            mapJavaTypeToCelType(componentToken.getRawType(), componentToken.getType(), classMap));
      }

      if (type.isInterface()
          && !List.class.isAssignableFrom(type)
          && !Map.class.isAssignableFrom(type)) {
        throw new IllegalArgumentException("Unsupported interface type: " + type.getName());
      }

      TypeToken<?> token = TypeToken.of(genericType);

      if (List.class.isAssignableFrom(type)) {
        Type elementType = ReflectionUtil.resolveGenericParameter(token, List.class, 0);
        return ListType.create(
            mapJavaTypeToCelType(ReflectionUtil.getRawType(elementType), elementType, classMap));
      }

      if (Map.class.isAssignableFrom(type)) {
        Type keyType = ReflectionUtil.resolveGenericParameter(token, Map.class, 0);
        Type valueType = ReflectionUtil.resolveGenericParameter(token, Map.class, 1);

        Class<?> rawKeyType = ReflectionUtil.getRawType(keyType);
        CelType celKeyType = mapJavaTypeToCelType(rawKeyType, keyType, classMap);
        if (!VALID_MAP_KEY_KINDS.contains(celKeyType.kind())
            || CelValue.class.isAssignableFrom(rawKeyType)
            || customScalars.containsKey(rawKeyType)) {
          throw new IllegalArgumentException(
              "Unsupported map key type " + rawKeyType.getName() + " (" + celKeyType.name() + ")");
        }

        return MapType.create(
            celKeyType,
            mapJavaTypeToCelType(ReflectionUtil.getRawType(valueType), valueType, classMap));
      }

      // Optional is a final class, so reference equality is equivalent to isAssignableFrom
      // but slightly more performant than tree traversal.
      if (type == Optional.class) {
        Type optionalType = ReflectionUtil.resolveGenericParameter(token, Optional.class, 0);
        return OptionalType.create(
            mapJavaTypeToCelType(ReflectionUtil.getRawType(optionalType), optionalType, classMap));
      }

      String typeName = getCelTypeName(type);
      if (classMap.containsKey(typeName)) {
        return StructTypeReference.create(typeName);
      }

      if (CelValue.class.isAssignableFrom(type)) {
        return SimpleType.DYN;
      }

      throw new IllegalArgumentException(
          "Unsupported Java type for CEL mapping: " + type.getName());
    }

    private ImmutableMap<String, PropertyAccessor> scanProperties(
        Class<?> clazz, Queue<Class<?>> queue) {
      ImmutableSet<String> properties = getProperties(clazz);
      ImmutableSet<String> excludedNames = excludedProperties.get(clazz);
      Set<String> unknownExclusions = Sets.difference(excludedNames, properties);
      Preconditions.checkArgument(
          unknownExclusions.isEmpty(),
          "Excluded properties %s not found in class %s.",
          unknownExclusions,
          clazz.getName());

      Map<String, PropertyAccessor> accessors = new LinkedHashMap<>();
      for (String propName : Sets.difference(properties, excludedNames)) {
        Method getter = findGetter(clazz, propName);
        Field backingField = findDeclaredField(clazz, propName);
        if (isIgnored(getter) || isIgnored(backingField)) {
          continue;
        }
        String celName = getCelName(clazz, propName, getter, backingField);
        buildPropertyAccessor(clazz, propName, getter, queue)
            .ifPresent(accessor ->
                Preconditions.checkArgument(
                    accessors.put(celName, accessor) == null,
                    "Duplicate CEL field name '%s' in class %s.",
                    celName,
                    clazz.getName()));
      }

      return ImmutableMap.copyOf(accessors);
    }

    private static boolean isIgnored(@Nullable AnnotatedElement element) {
      return element != null && element.isAnnotationPresent(CelIgnore.class);
    }

    private static String getCelName(
        Class<?> clazz, String propName, @Nullable Method getter, @Nullable Field backingField) {
      Optional<String> getterName = findCelName(getter);
      Optional<String> fieldName = findCelName(backingField);
      if (getterName.isPresent() && fieldName.isPresent() && !getterName.equals(fieldName)) {
        throw new IllegalArgumentException(
            String.format(
                "Conflicting @CelName values '%s' and '%s' for property '%s' in class %s.",
                getterName.get(), fieldName.get(), propName, clazz.getName()));
      }
      String celName = getterName.orElse(fieldName.orElse(propName));
      Preconditions.checkArgument(
          !celName.isEmpty(),
          "Empty @CelName for property '%s' in class %s.",
          propName,
          clazz.getName());
      return celName;
    }

    private static Optional<String> findCelName(@Nullable AnnotatedElement element) {
      return element == null
          ? Optional.empty()
          : Optional.ofNullable(element.getAnnotation(CelName.class)).map(CelName::value);
    }

    private Optional<PropertyAccessor> buildPropertyAccessor(
        Class<?> clazz, String propName, @Nullable Method getter, Queue<Class<?>> queue) {
      Field field = findField(clazz, propName);

      Class<?> propType;
      Type genericPropType;
      if (getter != null) {
        propType = getter.getReturnType();
        genericPropType = getter.getGenericReturnType();
      } else if (field != null) {
        propType = field.getType();
        genericPropType = field.getGenericType();
      } else {
        return Optional.empty();
      }

      ImmutableSet<Class<?>> referencedTypes = TypeReferenceCollector.collect(genericPropType);
      if (referencedTypes.stream().anyMatch(this::isExcludedType)) {
        return Optional.empty();
      }
      queue.addAll(referencedTypes);

      Function<Object, Object> compiledGetter =
          getter != null
              ? compileGetter(getter)
              : compileFieldGetter(Preconditions.checkNotNull(field));
      BiConsumer<Object, Object> compiledSetter = null;
      Method setter = findSetter(clazz, propName, propType);
      if (setter != null) {
        compiledSetter = compileSetter(setter);
      } else if (field != null
          && !Modifier.isFinal(field.getModifiers())
          && Primitives.wrap(field.getType()) == Primitives.wrap(propType)) {
        compiledSetter = compileFieldSetter(field);
      }

      return Optional.of(
          new PropertyAccessor(compiledGetter, compiledSetter, propType, genericPropType));
    }

    /**
     * Recursively explores a {@link Type} and collects candidate custom POJO classes nested inside
     * arrays, lists, maps, or optionals for subsequent property discovery.
     */
    private static final class TypeReferenceCollector {
      private final Set<Class<?>> collectedTypes = new HashSet<>();

      private static ImmutableSet<Class<?>> collect(Type type) {
        TypeReferenceCollector collector = new TypeReferenceCollector();
        collector.discover(type);
        return ImmutableSet.copyOf(collector.collectedTypes);
      }

      private void discover(Type type) {
        Preconditions.checkNotNull(type, "Type to discover cannot be null.");
        TypeToken<?> token = TypeToken.of(type);
        Class<?> rawType = token.getRawType();

        if (rawType.isArray()) {
          TypeToken<?> componentToken =
              Preconditions.checkNotNull(
                  token.getComponentType(), "Array component type cannot be null");
          discover(componentToken.getType());
          return;
        }

        if (List.class.isAssignableFrom(rawType)) {
          discover(ReflectionUtil.resolveGenericParameter(token, List.class, 0));
          return;
        }

        if (Map.class.isAssignableFrom(rawType)) {
          discover(ReflectionUtil.resolveGenericParameter(token, Map.class, 0));
          discover(ReflectionUtil.resolveGenericParameter(token, Map.class, 1));
          return;
        }

        if (rawType == Optional.class) {
          discover(ReflectionUtil.resolveGenericParameter(token, Optional.class, 0));
          return;
        }

        if (!CelValue.class.isAssignableFrom(rawType)) {
          collectedTypes.add(rawType);
        }
      }
    }

    private static Function<Object, Object> compileGetter(Method getter) {
      try {
        // Required to unreflect public getters of package-private classes registered from other
        // packages.
        getter.setAccessible(true);
        MethodHandle mh = LOOKUP.unreflect(getter);
        return instance -> {
          try {
            return mh.invoke(instance);
          } catch (Throwable t) {
            throw new IllegalStateException("Failed to invoke getter for " + getter, t);
          }
        };
      } catch (IllegalAccessException e) {
        throw new IllegalStateException("Failed to unreflect getter", e);
      }
    }

    private static Function<Object, Object> compileFieldGetter(Field field) {
      try {
        // Required to unreflect public fields of package-private classes registered from other
        // packages.
        field.setAccessible(true);
        MethodHandle mh = LOOKUP.unreflectGetter(field);
        return instance -> {
          try {
            return mh.invoke(instance);
          } catch (Throwable t) {
            throw new IllegalStateException("Failed to get field " + field, t);
          }
        };
      } catch (IllegalAccessException e) {
        throw new IllegalStateException("Failed to access field " + field, e);
      }
    }

    private static BiConsumer<Object, Object> compileSetter(Method setter) {
      try {
        setter.setAccessible(true);
        MethodHandle mh = LOOKUP.unreflect(setter);
        return (instance, value) -> {
          try {
            mh.invoke(instance, value);
          } catch (Throwable t) {
            throw new IllegalStateException("Failed to invoke setter for " + setter, t);
          }
        };
      } catch (IllegalAccessException e) {
        throw new IllegalStateException("Failed to unreflect setter", e);
      }
    }

    private static BiConsumer<Object, Object> compileFieldSetter(Field field) {
      try {
        field.setAccessible(true);
        MethodHandle mh = LOOKUP.unreflectSetter(field);
        return (instance, value) -> {
          try {
            mh.invoke(instance, value);
          } catch (Throwable t) {
            throw new IllegalStateException("Failed to set field " + field, t);
          }
        };
      } catch (IllegalAccessException e) {
        throw new IllegalStateException("Failed to access field " + field, e);
      }
    }

    private static @Nullable Method findGetter(Class<?> clazz, String propertyName) {
      String getterName = buildMethodName("get", propertyName);
      String isGetterName = buildMethodName("is", propertyName);

      Method isGetter = null;
      Method prefixLess = null;

      for (Method method : clazz.getMethods()) {
        if (method.isBridge() || method.isSynthetic() || !isGetter(method)) {
          continue;
        }
        String name = method.getName();
        if (name.equals(getterName)) {
          return method;
        }
        if (name.equals(isGetterName) && isBeanGetter(method)) {
          isGetter = method;
        }
        if (name.equals(propertyName)) {
          prefixLess = method;
        }
      }

      if (isGetter != null) {
        return isGetter;
      }
      return prefixLess;
    }

    private static @Nullable Field findField(Class<?> clazz, String propertyName) {
      for (Field field : clazz.getFields()) {
        if (field.getName().equals(propertyName)) {
          return field;
        }
      }
      return null;
    }

    private static @Nullable Method findSetter(
        Class<?> clazz, String propertyName, Class<?> propertyType) {
      String setterName = buildMethodName("set", propertyName);
      return stream(clazz.getMethods())
          .filter(m -> !m.isBridge() && !m.isSynthetic())
          .filter(m -> m.getName().equals(setterName))
          .filter(m -> m.getParameterCount() == 1)
          .filter(m -> m.getParameterTypes()[0].equals(propertyType))
          .findFirst()
          .orElse(null);
    }

    private static @Nullable Field findDeclaredField(Class<?> clazz, String fieldName) {
      for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
        for (Field field : current.getDeclaredFields()) {
          if (!Modifier.isStatic(field.getModifiers()) && field.getName().equals(fieldName)) {
            return field;
          }
        }
      }
      return null;
    }

    @VisibleForTesting
    static ImmutableSet<String> getProperties(Class<?> clazz) {
      ImmutableSet.Builder<String> properties = ImmutableSet.builder();
      for (Field field : clazz.getFields()) {
        if (Modifier.isStatic(field.getModifiers())) {
          continue;
        }
        properties.add(field.getName());
      }
      for (Method method : clazz.getMethods()) {
        if (!isGetter(method)) {
          continue;
        }
        String name = method.getName();
        if (isBeanGetter(method)) {
          properties.add(decapitalize(name.substring(name.startsWith("get") ? 3 : 2)));
        } else if (method.isAnnotationPresent(CelName.class)
            || findDeclaredField(clazz, name) != null) {
          properties.add(name);
        }
      }
      return properties.build();
    }

    private static boolean isGetter(Method method) {
      if (Modifier.isStatic(method.getModifiers())) {
        return false;
      }
      if (!Modifier.isPublic(method.getModifiers()) || method.getParameterCount() != 0) {
        return false;
      }
      if (method.getReturnType() == void.class) {
        return false;
      }
      String name = method.getName();
      return !OBJECT_METHOD_NAMES.contains(name);
    }

    private static boolean isBeanGetter(Method method) {
      String name = method.getName();
      return hasBeanPrefix(name, "get")
          || (hasBeanPrefix(name, "is")
              && Primitives.wrap(method.getReturnType()) == Boolean.class);
    }

    private static boolean hasBeanPrefix(String name, String prefix) {
      return name.length() > prefix.length()
          && name.startsWith(prefix)
          && !Character.isLowerCase(name.charAt(prefix.length()));
    }

    private static String decapitalize(String name) {
      Preconditions.checkArgument(name != null && !name.isEmpty());
      if (name.length() > 1
          && Character.isUpperCase(name.charAt(1))
          && Character.isUpperCase(name.charAt(0))) {
        return name;
      }
      char[] chars = name.toCharArray();
      chars[0] = Character.toLowerCase(chars[0]);
      return new String(chars);
    }

    private static String capitalize(String name) {
      return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String buildMethodName(String prefix, String propertyName) {
      return prefix + capitalize(propertyName);
    }

    private NativeTypeScanner(
        ImmutableMap<Class<?>, ToIntFunction<Enum<?>>> enumValueExtractors,
        ImmutableMap<Class<?>, CustomScalar> customScalars,
        Predicate<Class<?>> typeExclusion,
        ImmutableSetMultimap<Class<?>, String> excludedProperties) {
      this.enumValueExtractors = enumValueExtractors;
      this.customScalars = customScalars;
      this.typeExclusion = typeExclusion;
      this.excludedProperties = excludedProperties;
    }
  }

  @Immutable
  private static final class CustomScalar {
    private final CelType celType;

    @SuppressWarnings("Immutable")
    private final Function<Object, ?> toCel;

    @SuppressWarnings("Immutable")
    private final Function<Object, ?> fromCel;

    private boolean isValidRuntimeValue(Object runtimeValue) {
      if (celType instanceof OpaqueType) {
        return runtimeValue instanceof OpaqueValue
            && celType.equals(((OpaqueValue) runtimeValue).celType());
      }
      return SCALAR_ZERO_VALUES.get(celType).getClass().isInstance(runtimeValue);
    }

    private CustomScalar(CelType celType, Function<Object, ?> toCel, Function<Object, ?> fromCel) {
      this.celType = celType;
      this.toCel = toCel;
      this.fromCel = fromCel;
    }
  }

  @Immutable
  private static final class EnumMapping {
    // Enum<?> is not provably immutable; constants are only used as opaque keys/values.
    @SuppressWarnings("Immutable")
    private final ImmutableBiMap<Long, Enum<?>> numberToConstant;

    private final Long defaultValue;

    private EnumMapping(ImmutableBiMap<Long, Enum<?>> numberToConstant, Long defaultValue) {
      this.numberToConstant = numberToConstant;
      this.defaultValue = defaultValue;
    }
  }

  /**
   * NativeTypeRegistry holds the state produced by NativeTypeScanner and acts as a CelValueProvider
   * and CelTypeProvider for the CEL runtime.
   */
  @VisibleForTesting
  @Immutable
  static final class NativeTypeRegistry implements CelValueProvider, CelTypeProvider {

    private final ImmutableMap<String, Class<?>> classMap;
    private final ImmutableMap<String, CelType> typeMap;
    private final ImmutableMap<Class<?>, StructType> classToTypeMap;
    private final ImmutableMap<Class<?>, ImmutableMap<String, PropertyAccessor>> accessorMap;
    private final ImmutableMap<Class<?>, EnumMapping> enumMap;
    private final ImmutableMap<Class<?>, CustomScalar> customScalars;

    @SuppressWarnings("Immutable")
    private final ImmutableMap<Class<?>, Object> defaultValues;

    private final NativeValueConverter converter;

    private NativeTypeRegistry(NativeTypeScanner.ScanResult scanResult) {
      this.classMap = scanResult.classMap;
      this.typeMap = scanResult.typeMap;
      this.classToTypeMap = scanResult.classToTypeMap;
      this.accessorMap = scanResult.accessorMap;
      this.enumMap = scanResult.enumMap;
      this.customScalars = scanResult.customScalars;
      ImmutableMap.Builder<Class<?>, Object> defaultValuesBuilder =
          ImmutableMap.<Class<?>, Object>builder().put(Optional.class, Optional.empty());
      JAVA_TO_CEL_TYPE_MAP.forEach((javaType, celType) ->
          defaultValuesBuilder.put(
              javaType, SCALAR_ZERO_VALUES.getOrDefault(celType, NullValue.NULL_VALUE)));
      enumMap.forEach(
          (enumClass, mapping) -> defaultValuesBuilder.put(enumClass, mapping.defaultValue));
      customScalars.forEach((javaType, scalar) ->
          defaultValuesBuilder.put(
              javaType, SCALAR_ZERO_VALUES.getOrDefault(scalar.celType, NO_ZERO_VALUE)));
      this.defaultValues = defaultValuesBuilder.buildOrThrow();
      this.converter = new NativeValueConverter(this);
    }

    @Override
    public ImmutableList<CelType> types() {
      return ImmutableList.copyOf(typeMap.values());
    }

    @Override
    public Optional<CelType> findType(String typeName) {
      return Optional.ofNullable(typeMap.get(typeName));
    }

    @Override
    public Optional<Object> newValue(String typeName, Map<String, Object> fields) {
      Class<?> clazz = classMap.get(typeName);
      if (clazz == null) {
        return Optional.empty();
      }

      try {
        Constructor<?> constructor = clazz.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object instance = constructor.newInstance();
        ImmutableMap<String, PropertyAccessor> accessors = accessorMap.get(clazz);

        for (Map.Entry<String, Object> entry : fields.entrySet()) {
          PropertyAccessor accessor = accessors.get(entry.getKey());
          if (accessor == null) {
            throw new IllegalArgumentException(
                "Unknown field: " + entry.getKey() + " for type " + typeName);
          }
          Object value =
              converter.toNative(entry.getValue(), accessor.targetType, accessor.genericTargetType);
          accessor.setValue(instance, value);
        }

        StructType structType = classToTypeMap.get(clazz);
        return Optional.of(new PojoStructValue(instance, accessors, structType, defaultValues));
      } catch (NoSuchMethodException e) {
        throw new IllegalStateException(
            "Failed to create instance of "
                + typeName
                + ": No public no-argument constructor found.",
            e);
      } catch (CelRuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException("Failed to create instance of " + typeName, e);
      }
    }

    @Override
    public CelValueConverter celValueConverter() {
      return this.converter;
    }
  }

  /**
   * PropertyAccessor holds the compiled getter and setter for a property, along with its type
   * information.
   */
  @Immutable
  @SuppressWarnings("Immutable")
  private static final class PropertyAccessor {
    private final Function<Object, Object> getter;
    private final @Nullable BiConsumer<Object, Object> setter;
    private final Class<?> targetType;
    private final @Nullable Type genericTargetType;

    private PropertyAccessor(
        Function<Object, Object> getter,
        @Nullable BiConsumer<Object, Object> setter,
        Class<?> targetType,
        @Nullable Type genericTargetType) {
      this.getter = getter;
      this.setter = setter;
      this.targetType = targetType;
      this.genericTargetType = genericTargetType;
    }

    Object getValue(Object instance) {
      return getter.apply(instance);
    }

    Object getDefaultValue(ImmutableMap<Class<?>, Object> defaultValues) {
      Object defaultValue = defaultValues.get(targetType);
      if (defaultValue == NO_ZERO_VALUE) {
        throw new IllegalStateException(
            String.format(
                "Unset field of opaque type [%s] has no zero value; guard it with has() or .?",
                targetType.getName()));
      }
      if (defaultValue != null) {
        return defaultValue;
      }
      if (CelValue.class.isAssignableFrom(targetType)) {
        return NullValue.NULL_VALUE;
      }
      if (List.class.isAssignableFrom(targetType)) {
        return ImmutableList.of();
      }
      if (Map.class.isAssignableFrom(targetType)) {
        return ImmutableMap.of();
      }
      if (targetType.isArray()) {
        return Array.newInstance(targetType.getComponentType(), 0);
      }

      try {
        Constructor<?> constructor = targetType.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
      } catch (Exception e) {
        throw new IllegalStateException(
            String.format(
                "Failed to instantiate default instance for uninitialized field of type [%s]. "
                    + "Please ensure the class has a no-argument constructor or is initialized.",
                targetType.getName()),
            e);
      }
    }

    void setValue(Object instance, Object value) {
      if (setter != null) {
        setter.accept(instance, value);
      } else {
        throw new IllegalStateException("No setter found for property");
      }
    }
  }

  /** NativeValueConverter handles conversion between Java objects and CEL values. */
  @Immutable
  private static final class NativeValueConverter extends CelValueConverter {

    private final NativeTypeRegistry registry;

    private NativeValueConverter(NativeTypeRegistry registry) {
      this.registry = registry;
    }

    @Override
    public Object toRuntimeValue(Object value) {
      if (value instanceof CelValue) {
        return super.toRuntimeValue(value);
      }

      Class<?> clazz = value.getClass();
      if (value instanceof Enum) {
        clazz = ((Enum<?>) value).getDeclaringClass();
        EnumMapping enumMapping = registry.enumMap.get(clazz);
        if (enumMapping != null) {
          return enumMapping.numberToConstant.inverse().get(value);
        }
      }

      CustomScalar customScalar = registry.customScalars.get(clazz);
      if (customScalar != null) {
        Object runtimeValue = customScalar.toCel.apply(value);
        if (runtimeValue != null) {
          runtimeValue = normalizePrimitive(runtimeValue);
          if (customScalar.isValidRuntimeValue(runtimeValue)) {
            return runtimeValue;
          }
        }
        throw new CelInvalidArgumentException(
            String.format(
                "Custom scalar conversion for %s returned %s, expected %s",
                clazz.getName(), runtimeValue, customScalar.celType));
      }

      ImmutableMap<String, PropertyAccessor> accessors = registry.accessorMap.get(clazz);

      if (accessors != null) {
        return new PojoStructValue(
            value, accessors, registry.classToTypeMap.get(clazz), registry.defaultValues);
      }

      if (clazz.isArray() && clazz != byte[].class) {
        return convertArrayToList(value);
      }

      return super.toRuntimeValue(value);
    }

    Object toNative(Object value, Class<?> targetType, Type genericType) {
      if (CelValue.class.isAssignableFrom(targetType)) {
        value = toRuntimeValue(value);
      } else if (value instanceof CelValue) {
        value = super.maybeUnwrap(value);
      }
      CustomScalar customScalar = registry.customScalars.get(targetType);
      if (customScalar != null) {
        return convertCustomScalarToNative(customScalar, value, targetType);
      }
      if (targetType.isEnum()) {
        return convertEnumToNative(value, targetType);
      }
      if (targetType == Optional.class && value instanceof Optional) {
        Type elementType =
            ReflectionUtil.resolveGenericParameter(TypeToken.of(genericType), Optional.class, 0);
        return ((Optional<?>) value)
            .map(e -> toNative(e, ReflectionUtil.getRawType(elementType), elementType));
      }
      if (targetType == UnsignedLong.class) {
        if (value instanceof UnsignedLong) {
          return value;
        }
      }
      if (targetType == byte[].class && value instanceof CelByteString) {
        return ((CelByteString) value).toByteArray();
      }

      if (value instanceof List) {
        List<?> listValue = (List<?>) value;
        if (List.class.isAssignableFrom(targetType)) {
          return convertListToNative(listValue, targetType, genericType);
        }
        if (targetType.isArray() && targetType != byte[].class) {
          return convertListToArray(listValue, targetType, genericType);
        }
      }

      if (Map.class.isAssignableFrom(targetType) && value instanceof Map) {
        return convertMapToNative((Map<?, ?>) value, targetType, genericType);
      }

      Object converted = downcastPrimitives(value, targetType);
      if (!Primitives.wrap(targetType).isInstance(converted)) {
        throw new CelInvalidArgumentException(
            String.format(
                "Expected %s, got: %s", targetType.getName(), converted.getClass().getName()));
      }
      return converted;
    }

    // Safe reflection collection cast.
    @SuppressWarnings("unchecked")
    private List<?> convertListToNative(List<?> list, Class<?> targetType, Type genericType) {
      TypeToken<?> token = TypeToken.of(genericType);
      Type elementType = ReflectionUtil.resolveGenericParameter(token, List.class, 0);
      Class<?> componentType = ReflectionUtil.getRawType(elementType);

      boolean isConcreteClass =
          !targetType.isInterface() && !Modifier.isAbstract(targetType.getModifiers());

      // Instantiates concrete collection types to prevent ClassCastExceptions.
      // For example, if a POJO field is declared as a concrete implementation like
      // ArrayList<String>, assigning a Guava ImmutableList will fail at runtime due to type
      // mismatch.
      if (isConcreteClass) {
        List<Object> concreteList;
        try {
          concreteList = (List<Object>) targetType.getConstructor().newInstance();
        } catch (Exception e) {
          throw new IllegalStateException(
              "Failed to instantiate concrete collection class for field target type: "
                  + targetType.getName(),
              e);
        }

        for (Object element : list) {
          concreteList.add(toNative(element, componentType, elementType));
        }
        return concreteList;
      }

      ImmutableList.Builder<Object> builder = null;
      for (int i = 0; i < list.size(); i++) {
        Object element = list.get(i);
        Object converted = toNative(element, componentType, elementType);
        if (!Objects.equals(converted, element) && builder == null) {
          builder = ImmutableList.builderWithExpectedSize(list.size());
          for (int j = 0; j < i; j++) {
            builder.add(list.get(j));
          }
        }
        if (builder != null) {
          builder.add(converted);
        }
      }

      if (builder == null) {
        return list;
      }
      return builder.build();
    }

    // Safe reflection collection cast.
    @SuppressWarnings("unchecked")
    private Map<?, ?> convertMapToNative(Map<?, ?> map, Class<?> targetType, Type genericType) {
      TypeToken<?> token = TypeToken.of(genericType);
      Type keyType = ReflectionUtil.resolveGenericParameter(token, Map.class, 0);
      Type valueType = ReflectionUtil.resolveGenericParameter(token, Map.class, 1);
      Class<?> rawKeyType = ReflectionUtil.getRawType(keyType);
      Class<?> rawValueType = ReflectionUtil.getRawType(valueType);

      boolean isConcreteClass =
          !targetType.isInterface() && !Modifier.isAbstract(targetType.getModifiers());

      // Instantiates concrete map types to prevent ClassCastExceptions.
      // For example, if a POJO field is declared as a concrete implementation like HashMap<K, V>,
      // assigning a Guava ImmutableMap will fail at runtime due to type mismatch.
      if (isConcreteClass) {
        Map<Object, Object> concreteMap;
        try {
          concreteMap = (Map<Object, Object>) targetType.getConstructor().newInstance();
        } catch (Exception e) {
          throw new IllegalStateException(
              "Failed to instantiate concrete map class for field target type: "
                  + targetType.getName(),
              e);
        }

        for (Map.Entry<?, ?> entry : map.entrySet()) {
          concreteMap.put(
              toNative(entry.getKey(), rawKeyType, keyType),
              toNative(entry.getValue(), rawValueType, valueType));
        }
        return concreteMap;
      }

      ImmutableMap.Builder<Object, Object> builder = null;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        Object key = entry.getKey();
        Object val = entry.getValue();
        Object convertedKey = toNative(key, rawKeyType, keyType);
        Object convertedVal = toNative(val, rawValueType, valueType);

        if ((!Objects.equals(convertedKey, key) || !Objects.equals(convertedVal, val))
            && builder == null) {
          builder = ImmutableMap.builderWithExpectedSize(map.size());
          for (Map.Entry<?, ?> prevEntry : map.entrySet()) {
            if (Objects.equals(prevEntry.getKey(), entry.getKey())) {
              break;
            }
            builder.put(prevEntry.getKey(), prevEntry.getValue());
          }
        }

        if (builder != null) {
          builder.put(convertedKey, convertedVal);
        }
      }

      if (builder == null) {
        return map;
      }
      return builder.buildOrThrow();
    }

    private Object convertListToArray(List<?> list, Class<?> targetType, Type genericType) {
      Class<?> componentType = targetType.getComponentType();
      Object array = Array.newInstance(componentType, list.size());
      TypeToken<?> token = TypeToken.of(genericType);
      TypeToken<?> componentToken =
          Preconditions.checkNotNull(
              token.getComponentType(), "Array component type cannot be null");
      Type componentGenericType = componentToken.getType();

      for (int i = 0; i < list.size(); i++) {
        Object element = list.get(i);
        Object converted = toNative(element, componentType, componentGenericType);
        Array.set(array, i, converted);
      }
      return array;
    }

    private ImmutableList<Object> convertArrayToList(Object array) {
      int length = Array.getLength(array);
      ImmutableList.Builder<Object> builder = ImmutableList.builderWithExpectedSize(length);
      for (int i = 0; i < length; i++) {
        Object element = Array.get(array, i);
        if (element == null) {
          throw new CelInvalidArgumentException(String.format("Element at index %d is null.", i));
        }
        builder.add(toRuntimeValue(element));
      }
      return builder.build();
    }

    private static Object convertCustomScalarToNative(
        CustomScalar customScalar, Object value, Class<?> targetType) {
      if (customScalar.celType instanceof OpaqueType
          ? value instanceof NullValue
          : !customScalar.isValidRuntimeValue(value)) {
        throw new CelInvalidArgumentException(
            String.format(
                "Expected %s for %s, got: %s", customScalar.celType, targetType.getName(), value));
      }
      Object converted;
      try {
        converted = customScalar.fromCel.apply(value);
      } catch (CelRuntimeException e) {
        throw e;
      } catch (RuntimeException e) {
        throw new CelInvalidArgumentException(e);
      }
      if (!targetType.isInstance(converted)) {
        throw new CelInvalidArgumentException(
            String.format("Expected %s, got: %s", targetType.getName(), converted));
      }
      return converted;
    }

    private Enum<?> convertEnumToNative(Object value, Class<?> targetType) {
      if (!(value instanceof Long)) {
        throw new CelInvalidArgumentException(
            String.format(
                "Expected int value for enum %s, got: %s",
                targetType.getName(), value.getClass().getName()));
      }
      Long enumValue = (Long) value;
      int enumNumber = checkedCast(enumValue, Ints::checkedCast);
      Enum<?> constant = registry.enumMap.get(targetType).numberToConstant.get(enumValue);
      if (constant == null) {
        throw new CelInvalidArgumentException(
            String.format("Unknown enum value %d for %s", enumNumber, targetType.getName()));
      }
      return constant;
    }

    private Object downcastPrimitives(Object value, Class<?> targetType) {
      Class<?> wrappedTargetType = Primitives.wrap(targetType);
      if (value instanceof Long) {
        long longValue = (Long) value;
        if (wrappedTargetType == Integer.class) {
          return checkedCast(longValue, Ints::checkedCast);
        }
        if (wrappedTargetType == Short.class) {
          return checkedCast(longValue, Shorts::checkedCast);
        }
        if (wrappedTargetType == Byte.class) {
          return checkedCast(longValue, SignedBytes::checkedCast);
        }
      }
      if (wrappedTargetType == Float.class && value instanceof Double) {
        return ((Double) value).floatValue();
      }

      return value;
    }

    private static <T> T checkedCast(long value, LongFunction<T> cast) {
      try {
        return cast.apply(value);
      } catch (IllegalArgumentException e) {
        throw new CelNumericOverflowException(e);
      }
    }

    @Override
    protected Object normalizePrimitive(Object value) {
      if (value instanceof Byte || value instanceof Short) {
        return ((Number) value).longValue();
      }
      return super.normalizePrimitive(value);
    }
  }

  /** PojoStructValue represents a native Java object as a CEL struct value. */
  @SuppressWarnings("Immutable")
  private static final class PojoStructValue extends StructValue<String, Object> {
    private final Object instance;
    private final ImmutableMap<String, PropertyAccessor> accessors;
    private final StructType celType;
    private final ImmutableMap<Class<?>, Object> defaultValues;

    private PojoStructValue(
        Object instance,
        ImmutableMap<String, PropertyAccessor> accessors,
        StructType celType,
        ImmutableMap<Class<?>, Object> defaultValues) {
      this.instance = instance;
      this.accessors = accessors;
      this.celType = celType;
      this.defaultValues = defaultValues;
    }

    @Override
    public Object value() {
      return instance;
    }

    @Override
    public boolean isZeroValue() {
      throw new UnsupportedOperationException(
          "isZeroValue is unsupported for ordinary Java POJOs. Please implement StructValue"
              + " directly on the backing class if zero-value trait support is required.");
    }

    @Override
    public CelType celType() {
      return celType;
    }

    @Override
    public Object select(String field) {
      // Intentionally not proxying `find` here to avoid Optional wrapper allocations.
      PropertyAccessor accessor = accessors.get(field);
      if (accessor != null) {
        Object value = accessor.getValue(instance);
        if (value == null) {
          return accessor.getDefaultValue(defaultValues);
        }
        return value;
      }
      throw CelAttributeNotFoundException.forFieldResolution(field);
    }

    @Override
    public Optional<Object> find(String field) {
      PropertyAccessor accessor = accessors.get(field);
      if (accessor == null) {
        return Optional.empty();
      }
      Object value = accessor.getValue(instance);
      return Optional.ofNullable(value);
    }
  }

  private static String getCelTypeName(Class<?> clazz) {
    String canonicalName = clazz.getCanonicalName();
    if (canonicalName == null) {
      throw new IllegalArgumentException(
          "Cannot get canonical name for class: "
              + clazz.getName()
              + ". Anonymous or local classes are not supported.");
    }
    return canonicalName;
  }

  private CelNativeTypesExtensions(NativeTypeRegistry registry) {
    this.registry = registry;
  }
}
