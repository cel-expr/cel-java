// Copyright 2024 Google LLC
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

package dev.cel.common.formats;

import static dev.cel.common.formats.YamlHelper.ERROR;
import static dev.cel.common.formats.YamlHelper.assertYamlType;

import com.google.common.base.CharMatcher;
import com.google.common.collect.ImmutableList;
import dev.cel.common.CelIssue;
import dev.cel.common.CelSourceLocation;
import dev.cel.common.Source;
import dev.cel.common.annotations.Internal;
import dev.cel.common.formats.YamlHelper.YamlNodeType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.DumperOptions.ScalarStyle;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;

/**
 * Class to assist with storing generic configuration parsing context.
 *
 * <p>CEL Library Internals. Do not use.
 */
@Internal
public final class YamlParserContextImpl implements ParserContext<Node> {

  private static final CharMatcher BLANK_LINE = CharMatcher.anyOf(" \r");

  private final ArrayList<CelIssue> issues;
  private final HashMap<Long, CelSourceLocation> idToLocationMap;
  private final HashMap<Long, Integer> idToOffsetMap;
  private final Source policySource;
  private long id;

  @Override
  public void reportError(long id, String message) {
    issues.add(CelIssue.formatError(idToLocationMap.get(id), message));
  }

  @Override
  public List<CelIssue> getIssues() {
    return issues;
  }

  @Override
  public Map<Long, Integer> getIdToOffsetMap() {
    return idToOffsetMap;
  }

  @Override
  public ValueString newYamlString(Node node) {
    long id = collectMetadata(node);
    if (!assertYamlType(this, id, node, YamlNodeType.STRING, YamlNodeType.TEXT)) {
      return ValueString.of(id, ERROR);
    }

    ScalarNode scalarNode = (ScalarNode) node;
    return ValueString.of(id, scalarNode.getValue());
  }

  @Override
  public ValueString newSourceString(Node node) {
    long id = collectMetadata(node);
    if (!assertYamlType(this, id, node, YamlNodeType.STRING, YamlNodeType.TEXT)) {
      return ValueString.of(id, ERROR);
    }

    ScalarNode scalarNode = (ScalarNode) node;
    ScalarStyle style = scalarNode.getScalarStyle();
    if ((style.equals(ScalarStyle.FOLDED) || style.equals(ScalarStyle.LITERAL))
        && hasOnlyNewlineBreaks(node)) {
      int firstLine = idToLocationMap.get(id).getLine();
      if (firstLine == toSourceLocation(node.getStartMark().getIndex()).getLine()) {
        return ValueString.of(id, "");
      }
      int lastLine = blockScalarLastLine(node);
      while (BLANK_LINE.matchesAllOf(policySource.getSnippet(lastLine).orElse(""))) {
        lastLine--;
      }
      ImmutableList<Integer> lineOffsets = policySource.getContent().lineOffsets();
      int startOffset = lineOffsets.get(firstLine - 2);
      idToOffsetMap.put(id, startOffset);

      return ValueString.of(
          id, policySource.getContent().substring(startOffset, lineOffsets.get(lastLine - 1) - 1));
    }

    return ValueString.of(id, scalarNode.getValue());
  }

  @Override
  public long collectMetadata(Node node) {
    long id = nextId();
    CelSourceLocation start = toSourceLocation(node.getStartMark().getIndex());
    int line = start.getLine();
    int column = start.getColumn();
    if (node instanceof ScalarNode) {
      DumperOptions.ScalarStyle style = ((ScalarNode) node).getScalarStyle();
      switch (style) {
        case SINGLE_QUOTED:
        case DOUBLE_QUOTED:
          column++;
          break;
        case LITERAL:
        case FOLDED:
          int lastLine = blockScalarLastLine(node);
          for (int contentLine = line + 1; contentLine <= lastLine; contentLine++) {
            String snippet = policySource.getSnippet(contentLine).orElse("");
            if (!BLANK_LINE.matchesAllOf(snippet)) {
              line = contentLine;
              column = CharMatcher.isNot(' ').indexIn(snippet);
              break;
            }
          }
          break;
        default:
          break;
      }
    }
    idToLocationMap.put(id, CelSourceLocation.of(line, column));

    int offset = 0;
    if (line > 1) {
      offset = policySource.getContent().lineOffsets().get(line - 2) + column;
    }
    idToOffsetMap.put(id, offset);

    return id;
  }

  @Override
  public long nextId() {
    return ++id;
  }

  private CelSourceLocation toSourceLocation(int offset) {
    ImmutableList<Integer> lineOffsets = policySource.getContent().lineOffsets();
    int index = Collections.binarySearch(lineOffsets, offset);
    int line = index >= 0 ? index + 2 : -index;
    int lineStart = line > 1 ? lineOffsets.get(line - 2) : 0;
    return CelSourceLocation.of(line, offset - lineStart);
  }

  private int blockScalarLastLine(Node node) {
    return toSourceLocation(node.getEndMark().getIndex() - 1).getLine();
  }

  /** Whether YAML and the source agree on line breaks, i.e. the node has no bare CR or LS/PS. */
  private boolean hasOnlyNewlineBreaks(Node node) {
    return node.getEndMark().getLine() - node.getStartMark().getLine()
        == toSourceLocation(node.getEndMark().getIndex()).getLine()
            - toSourceLocation(node.getStartMark().getIndex()).getLine();
  }

  public static ParserContext<Node> newInstance(Source source) {
    return new YamlParserContextImpl(source);
  }

  private YamlParserContextImpl(Source source) {
    this.issues = new ArrayList<>();
    this.idToLocationMap = new HashMap<>();
    this.idToOffsetMap = new HashMap<>();
    this.policySource = source;
  }
}
