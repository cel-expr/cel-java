// Copyright 2022 Google LLC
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

package dev.cel.common;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class CelOptionsTest {

  @Test
  public void current_success_celOptions() {
    CelOptions options = CelOptions.current().build();
    assertThat(options).isNotNull();
    assertThat(options.enableRegexPartialMatch()).isTrue();
  }

  @Test
  public void current_defaults() {
    // Defaults that aren't represented in deprecated CelOptions
    assertThat(CelOptions.current().build().enableUnknownTracking()).isFalse();
    assertThat(CelOptions.current().build().enablePrattParser()).isFalse();
    assertThat(CelOptions.current().build().enableIeee754ContainerEquality()).isTrue();
    assertThat(CelOptions.DEFAULT.maxTypeComplexity()).isEqualTo(64);
    assertThat(CelOptions.LEGACY.maxTypeComplexity()).isEqualTo(64);
  }

  @Test
  public void maxTypeComplexity_positiveAndNegativeAllowed() {
    CelOptions positive = CelOptions.current().maxTypeComplexity(10).build();
    CelOptions disabled = CelOptions.current().maxTypeComplexity(-1).build();

    assertThat(positive.maxTypeComplexity()).isEqualTo(10);
    assertThat(disabled.maxTypeComplexity()).isEqualTo(-1);
  }

  @Test
  public void maxTypeComplexity_zero_throws() {
    CelOptions.Builder builder = CelOptions.current().maxTypeComplexity(0);

    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, builder::build);

    assertThat(e).hasMessageThat().contains("maxTypeComplexity cannot be 0");
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated compatibility methods
  public void enableHeterogeneousNumericComparisons_true_isNoOp() {
    CelOptions.Builder builder = CelOptions.newBuilder();

    assertThat(builder.enableHeterogeneousNumericComparisons(true)).isSameInstanceAs(builder);
    assertThat(CelOptions.DEFAULT.enableHeterogeneousNumericComparisons()).isTrue();
    assertThat(CelOptions.LEGACY.enableHeterogeneousNumericComparisons()).isTrue();
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated compatibility methods
  public void enableHeterogeneousNumericComparisons_false_throws() {
    CelOptions.Builder builder = CelOptions.DEFAULT.toBuilder();

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> builder.enableHeterogeneousNumericComparisons(false));

    assertThat(e)
        .hasMessageThat()
        .contains("enableHeterogeneousNumericComparisons cannot be disabled");
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated compatibility methods
  public void enableTimestampEpoch_true_isNoOp() {
    CelOptions.Builder builder = CelOptions.newBuilder();

    assertThat(builder.enableTimestampEpoch(true)).isSameInstanceAs(builder);
    assertThat(CelOptions.DEFAULT.enableTimestampEpoch()).isTrue();
    assertThat(CelOptions.LEGACY.enableTimestampEpoch()).isTrue();
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated compatibility methods
  public void enableTimestampEpoch_false_throws() {
    CelOptions.Builder builder = CelOptions.DEFAULT.toBuilder();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> builder.enableTimestampEpoch(false));

    assertThat(e).hasMessageThat().contains("enableTimestampEpoch cannot be disabled");
  }
}
