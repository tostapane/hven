// Checks a tool-call grammar against the calls LfmQuotesTest.kt gives the parser: it must accept exactly the calls that
// run. No model is loaded. Run from hven/:
//   cmake --build evaluation/runner/build/native --target grammar_test
//   evaluation/runner/build/native/grammar_test core/src/commonMain/resources/lfm25.gbnf core/src/jvmTest/resources/lfm-quotes.tsv
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include <string>

#include "llama-grammar.h"
#include "unicode.h"

// Without a vocabulary the grammar can't name tokens, so LFM's call markers become plain text.
static std::string plain_markers(std::string grammar) {
    for (const std::string marker : {"<|tool_call_start|>", "<|tool_call_end|>"}) {
        for (size_t at = grammar.find(marker); at != std::string::npos; at = grammar.find(marker, at + marker.size() + 2)) {
            grammar.replace(at, marker.size(), "\"" + marker + "\"");
        }
    }
    return grammar;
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
        std::string call = line.substr(tab + 1);
        total++;
        if (accepts(grammar, call) != runs) {
            wrong++;
            printf("%s by the grammar: %s\n", runs ? "Rejected" : "Accepted", call.c_str());
        }
    }
    printf("%d of %d calls agree with the parser\n", total - wrong, total);
    return wrong ? 1 : 0;
}
