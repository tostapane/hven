// Checks a tool-call grammar against calls the parser reads: it must accept exactly the calls that run. No model is loaded.
// The cases: lfm-quotes.tsv (LfmQuotesTest.kt) for lfm25.gbnf, ministral-calls.tsv (MinistralFormatTest.kt) for
// ministral3.gbnf, and the grammars of tool routing that RoutingTest.kt writes
// with their cases to core/build/routing-grammars/. Run from hven/:
//   cmake --build evaluation/runner/build/native --target grammar_test
//   evaluation/runner/build/native/grammar_test core/src/commonMain/resources/lfm25.gbnf core/src/jvmTest/resources/lfm-quotes.tsv
//   evaluation/runner/build/native/grammar_test core/src/commonMain/resources/ministral3.gbnf core/build/ministral-calls.tsv
//   for g in core/build/routing-grammars/*.gbnf; do evaluation/runner/build/native/grammar_test $g ${g%.gbnf}.tsv || break; done
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include <string>

#include "llama-grammar.h"
#include "unicode.h"

// Without a vocabulary the grammar can't name tokens, so the call markers of LFM, Gemma and Ministral (by id) become plain text.
static std::string plain_markers(std::string grammar) {
    for (const std::string marker : {"<|tool_call_start|>", "<|tool_call_end|>", "<|tool_call>", "<tool_call|>", "<|\"|>", "<[9]>", "<[32]>"}) {
        std::string text = marker == "<|\"|>" ? "\"<|\\\"|>\"" : marker == "<[9]>" ? "\"[TOOL_CALLS]\"" : marker == "<[32]>" ? "\"[ARGS]\""
                                                                                              : "\"" + marker + "\"";
        for (size_t at = grammar.find(marker); at != std::string::npos; at = grammar.find(marker, at + text.size())) {
            if (at > 0 && grammar[at - 1] == '"') continue;  // already in a string
            grammar.replace(at, marker.size(), text);
        }
    }
    return grammar;
}

// A case's call, where "\n" stands for a line break (Qwen's calls have them).
static std::string unescaped(std::string call) {
    for (size_t at = call.find("\\n"); at != std::string::npos; at = call.find("\\n", at + 1)) call.replace(at, 2, "\n");
    return call;
}

// Whether the grammar matches the whole text, one character at a time.
static bool accepts(const std::string &grammar, const std::string &text) {
    llama_grammar *parsed = llama_grammar_init_impl(nullptr, grammar.c_str(), "root", false, nullptr, 0, nullptr, 0);
    if (!parsed) {
        printf("The grammar doesn't parse.\n");
        exit(2);
    }
    bool alive = true;
    for (uint32_t character : unicode_cpts_from_utf8(text)) {
        llama_grammar_accept(parsed, character);
        if (llama_grammar_get_stacks(parsed).empty()) {
            alive = false;
            break;
        }
    }
    bool complete = false;
    for (const auto &stack : llama_grammar_get_stacks(parsed)) complete = complete || (alive && stack.empty());
    llama_grammar_free_impl(parsed);
    return complete;
}

int main(int argc, char **argv) {
    if (argc != 3) {
        printf("Usage: %s GRAMMAR CASES\n", argv[0]);
        return 2;
    }
    std::stringstream file;
    file << std::ifstream(argv[1]).rdbuf();
    std::string grammar = plain_markers(file.str());
    std::ifstream cases(argv[2]);
    int total = 0, wrong = 0;
    for (std::string line; std::getline(cases, line);) {
        if (line.empty()) continue;
        size_t tab = line.find('\t');
        bool runs = line.substr(0, tab) != "-";
        std::string call = unescaped(line.substr(tab + 1));
        total++;
        if (accepts(grammar, call) != runs) {
            wrong++;
            printf("%s by the grammar: %s\n", runs ? "Rejected" : "Accepted", call.c_str());
        }
    }
    printf("%d of %d calls agree with the parser\n", total - wrong, total);
    return wrong ? 1 : 0;
}
