/*
 * ConnectBot SSH Library
 * Copyright 2026 Kenny Root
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

package org.connectbot.sshlib.client.verification

import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.transition.Transition
import ru.nsk.kstatemachine.transition.TransitionParams
import java.io.File
import java.util.IdentityHashMap

/**
 * Count actual KStateMachine transitions, including parent-state and guarded
 * transitions sharing an event class. No Kotlin metadata supplies a TLA+ outcome.
 */
internal class TransitionCoverage {
    private val declared = mutableMapOf<String, Set<String>>()
    private val initial = sortedMapOf<String, String>()
    private val triggered = sortedMapOf<String, MutableSet<String>>()

    fun attach(family: String, owner: Any, field: String, command: () -> String) {
        val machine = owner.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(owner) as StateMachine
        // createStdLibStateMachine starts before its constructor returns.
        // Observe the initial leaf for every construction instead of counting
        // the framework's automatic transition as a protocol operation.
        val constructor = if (family == "Channel") command() else "Init"
        val start = owner.activeState(field)
        check(initial.getOrPut("$family/@$constructor") { start } == start)
        val startup = machine.transitions.single { it.name == "start transition" }
        val names = IdentityHashMap<Transition<*>, String>()
        fun visit(state: IState) {
            state.transitions.forEachIndexed { index, transition ->
                if (transition === startup) return@forEachIndexed
                val source = state.name ?: "root"
                val name = transition.name ?: "#$index"
                names[transition] = "$family/$source.$name"
            }
            state.states.forEach(::visit)
        }
        visit(machine)
        val inventory = names.values.toSet()
        check(names.size == inventory.size && inventory.isNotEmpty()) { "Ambiguous transitions in $family" }
        check(declared.getOrPut(family) { inventory } == inventory) { "Unstable transitions in $family" }
        machine.addListener(object : StateMachine.Listener {
            override suspend fun onTransitionTriggered(transitionParams: TransitionParams<*>) {
                val name = names.getValue(transitionParams.transition)
                triggered.getOrPut(name) { sortedSetOf() }.add(command().substringBefore('@'))
            }
        })
    }

    fun finish(output: File) {
        val expected = declared.values.flatten().toSet()
        check(triggered.keys == expected) {
            "Unreplayed Kotlin transitions ${expected - triggered.keys}, unknown ${triggered.keys - expected}"
        }
        output.bufferedWriter().use { stream ->
            for ((constructor, state) in initial) stream.appendLine("$constructor\t$state")
            for ((name, commands) in triggered) stream.appendLine("$name\t${commands.joinToString(",")}")
        }
    }
}
