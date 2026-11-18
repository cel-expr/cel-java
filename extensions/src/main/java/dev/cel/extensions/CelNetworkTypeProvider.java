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

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.Immutable;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import java.util.Optional;

/** {@link CelTypeProvider} supplying the opaque types defined by the CEL Network extension. */
@Immutable
final class CelNetworkTypeProvider implements CelTypeProvider {

  private static final ImmutableMap<String, CelType> NETWORK_TYPES =
      ImmutableMap.of(
          CelIpAddress.IP_TYPE.name(),
          CelIpAddress.IP_TYPE,
          CelCidr.CIDR_TYPE.name(),
          CelCidr.CIDR_TYPE);

  static final CelTypeProvider INSTANCE = new CelNetworkTypeProvider();

  @Override
  public ImmutableCollection<CelType> types() {
    return NETWORK_TYPES.values();
  }

  @Override
  public Optional<CelType> findType(String typeName) {
    return Optional.ofNullable(NETWORK_TYPES.get(typeName));
  }

  private CelNetworkTypeProvider() {}
}
