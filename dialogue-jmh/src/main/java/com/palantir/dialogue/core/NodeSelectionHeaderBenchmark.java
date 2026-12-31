/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.dialogue.core;

import java.util.List;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

@State(Scope.Thread)
@SuppressWarnings({"VisibilityModifier", "DesignForExtension"})
public class NodeSelectionHeaderBenchmark {
    @Param({"BALANCED", "PIN_UNTIL_ERROR", "PIN_UNTIL_ERROR_WITHOUT_RESHUFFLE", "BALANCED, PIN_UNTIL_ERROR"})
    public String header;

    @Benchmark
    public List<DialogueNodeSelectionStrategy> parse() {
        return DialogueNodeSelectionStrategy.fromHeader(header);
    }
}
