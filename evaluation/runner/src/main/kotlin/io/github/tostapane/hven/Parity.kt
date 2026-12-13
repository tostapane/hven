// Prints the scripted chats and the storage rules as this computer runs them, for evaluation/scripts/parity_test.py.
package io.github.tostapane.hven

suspend fun main() = (storageRules(SimulatedStorage()) + scriptedChats(simulatedPhone { scriptTime })).forEach(out::println)
