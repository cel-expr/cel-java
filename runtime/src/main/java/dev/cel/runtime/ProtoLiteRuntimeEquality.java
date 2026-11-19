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

package dev.cel.runtime;

import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.Immutable;
import com.google.protobuf.MessageLite;
import com.google.protobuf.MessageLiteOrBuilder;
import dev.cel.common.CelOptions;
import dev.cel.common.values.CelValueConverter;
import dev.cel.common.values.CelValueProvider;
import dev.cel.common.values.CombinedCelValueProvider;
import dev.cel.common.values.ProtoLiteCelValueConverter;
import java.util.Optional;

/** {@link RuntimeEquality} for protobuf lite messages known to a {@link CelValueProvider}. */
@Immutable
final class ProtoLiteRuntimeEquality extends RuntimeEquality {

  private final ImmutableList<ProtoLiteCelValueConverter> converters;

  static ProtoLiteRuntimeEquality create(CelOptions celOptions, CelValueProvider celValueProvider) {
    ImmutableList.Builder<ProtoLiteCelValueConverter> converters = ImmutableList.builder();
    addConverters(celValueProvider, converters);
    return new ProtoLiteRuntimeEquality(celOptions, converters.build());
  }

  private static void addConverters(
      CelValueProvider provider, ImmutableList.Builder<ProtoLiteCelValueConverter> converters) {
    if (provider instanceof CombinedCelValueProvider) {
      for (CelValueProvider child : ((CombinedCelValueProvider) provider).valueProviders()) {
        addConverters(child, converters);
      }
      return;
    }
    CelValueConverter converter = provider.celValueConverter();
    if (converter instanceof ProtoLiteCelValueConverter) {
      converters.add((ProtoLiteCelValueConverter) converter);
    }
  }

  @Override
  boolean protoEquals(MessageLiteOrBuilder x, MessageLiteOrBuilder y) {
    if (x instanceof MessageLite && y instanceof MessageLite) {
      for (ProtoLiteCelValueConverter converter : converters) {
        Optional<Boolean> result = converter.messageEquals((MessageLite) x, (MessageLite) y);
        if (result.isPresent()) {
          return result.get();
        }
      }
    }
    return super.protoEquals(x, y);
  }

  @Override
  public int hashCode(Object object) {
    if (!celOptions.disableCelStandardEquality() && object instanceof MessageLite) {
      for (ProtoLiteCelValueConverter converter : converters) {
        Optional<Integer> result = converter.messageHashCode((MessageLite) object);
        if (result.isPresent()) {
          return result.get();
        }
      }
    }
    return super.hashCode(object);
  }

  private ProtoLiteRuntimeEquality(
      CelOptions celOptions, ImmutableList<ProtoLiteCelValueConverter> converters) {
    super(RuntimeHelpers.create(), celOptions);
    this.converters = converters;
  }
}
