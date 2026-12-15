// Checks thinking.h with made-up scores and a model's real vocabulary. It loads no weights, so nothing is generated. Run from hven/:
//   cmake --build evaluation/runner/build/native --target thinking_test
//   evaluation/runner/build/native/thinking_test MODEL.gguf
#include <cstdio>
#include <cstdlib>

#include "thinking.h"

static const llama_vocab *vocab;
static llama_token OPEN, CLOSE, CALL;
static constexpr float TEMPERATURE = 0.2f;

static void check(bool right, const char *what) {
    if (right) return;
    printf("FAILED: %s\n", what);
    exit(1);
}

static std::vector<llama_token> tokens(const std::string &text) {
    std::vector<llama_token> out(text.size() + 8);
    out.resize(llama_tokenize(vocab, text.data(), text.size(), out.data(), out.size(), false, true));
    return out;
}

// The sampler chain of hven.cpp, without the grammar. Scores are 0, and what a test sets.
struct Chain {
    llama_sampler *chain = llama_sampler_chain_init(llama_sampler_chain_default_params());
    Thinking *thinking = new Thinking{vocab, OPEN, CLOSE, CALL, TEMPERATURE};
    llama_sampler *step = llama_sampler_init(&thinking_sampler, thinking);
    std::vector<float> scores = std::vector<float>(llama_vocab_n_tokens(vocab), 0.0f);

    Chain(int method, float value) {
        thinking->method = method;
        thinking->value = value;
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(scores.size(), 64, 1.05f, 0.0f, 0.0f));
        llama_sampler_chain_add(chain, step);
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(80));
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(1.0f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(TEMPERATURE));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(42));
    }
    ~Chain() { llama_sampler_free(chain); }

    std::vector<llama_token_data> candidates() {
        std::vector<llama_token_data> all;
        for (size_t i = 0; i < scores.size(); i++) all.push_back({static_cast<llama_token>(i), scores[i], 0});
        return all;
    }

    // Picks a token with the whole chain, as llama_sampler_sample does.
    llama_token pick() {
        auto all = candidates();
        llama_token_data_array array{all.data(), all.size(), -1, false};
        llama_sampler_apply(chain, &array);
        llama_token token = array.data[array.selected].id;
        llama_sampler_accept(chain, token);
        return token;
    }

    // What the model wrote so far.
    void write(const std::string &text) { for (auto token : tokens(text)) llama_sampler_accept(chain, token); }

    // Only this step: whether it leaves nothing but the closing token, and by how much it raised its score.
    // masked: an earlier step forbade the closing token, as the grammar does inside a call.
    bool forces(float *raised = nullptr, bool masked = false) {
        auto all = candidates(), before = all;
        if (masked) all[CLOSE].logit = -INFINITY;
        llama_token_data_array array{all.data(), all.size(), -1, false};
        llama_sampler_apply(step, &array);
        if (array.size == 1) {
            check(array.data[0].id == CLOSE, "only the closing token can be forced");
            return true;
        }
        check(array.size == before.size(), "candidates were lost");
        if (raised) *raised = all[CLOSE].logit - before[CLOSE].logit;
        for (size_t i = 0; i < all.size(); i++) check(static_cast<llama_token>(i) == CLOSE || all[i].logit == before[i].logit, "another token's score changed");
        return false;
    }
};

// The model always wants the word: the reply is <think>, limit words, one </think>, and then the word again.
static void caps() {
    llama_token word = tokens(" milk")[0];
    for (int limit : {32, 64, 128}) {
        Chain c(Thinking::CAP, limit);
        c.scores[word] = 30;
        for (int block = 1; block <= 2; block++) {  // the second block counts from 0 again
            llama_sampler_accept(c.chain, OPEN);
            for (int i = 0; i < limit; i++) check(c.pick() == word, "the cap came too early");
            check(c.pick() == CLOSE, "the cap didn't close");
            for (int i = 0; i < 200; i++) check(c.pick() == word, "the cap acted outside the reasoning");
            check(c.thinking->blocks == block && c.thinking->tokens == block * limit, "wrong counts");
            check(c.thinking->events.size() == 2u * block && c.thinking->events[2 * block - 2] == limit &&
                  c.thinking->events[2 * block - 1] == double(Thinking::FORCED), "the forced end wasn't written down");
        }
        llama_sampler_reset(c.chain);
        check(!c.thinking->blocks && !c.thinking->tokens && c.thinking->events.empty() && !c.thinking->inside, "a new reply starts from nothing");
        llama_sampler_accept(c.chain, OPEN);
        c.scores[CLOSE] = 60;
        check(c.pick() == CLOSE && c.thinking->events[1] == double(Thinking::NATURAL), "the model can close earlier by itself");
    }
}

// Doubling the odds every k tokens is adding T ln 2 · n/k to the score. It's worked out from zero each time.
static void odds() {
    for (int k : {16, 32, 64}) {
        Chain c(Thinking::ODDS, k);
        float raised = 1;
        check(!c.forces(&raised) && raised == 0, "odds changed outside the reasoning");
        llama_sampler_accept(c.chain, OPEN);
        llama_token word = tokens(" milk")[0];
        for (int n = 0; n <= 3 * k; n++) {
            check(!c.forces(&raised) && !c.forces(&raised), "odds never force");
            check(std::fabs(std::exp(raised / TEMPERATURE) / std::exp2(static_cast<float>(n) / k) - 1) < 1e-3, "wrong odds");
            llama_sampler_accept(c.chain, word);
        }
        check(c.thinking->events.empty(), "nothing ended");
    }
}

// Calls and half characters.
static void left_alone() {
    for (int method : {Thinking::CAP, Thinking::ODDS}) {
        Chain c(method, 1);
        llama_sampler_accept(c.chain, OPEN);
        c.write("Set it now.");
        check(!c.forces(nullptr, true), "a masked token was forced");
        llama_sampler_accept(c.chain, CALL);
        float raised = 1;
        check(!c.forces(&raised) && raised == 0, "a call was changed");
        check(c.thinking->events.back() == double(Thinking::UNCLOSED), "reasoning cut by a call is written down");
    }
    auto parts = tokens("𓀀");
    check(parts.size() > 1, "this character should take several tokens");
    Chain cap(Thinking::CAP, 1);
    llama_sampler_accept(cap.chain, OPEN);
    for (auto part : parts) {
        check(!cap.forces(), "the cap cut a character in half");
        llama_sampler_accept(cap.chain, part);
    }
    check(cap.forces(), "the cap closes after the whole character");

}

int main(int, char **args) {
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    llama_model_params params = llama_model_default_params();
    params.vocab_only = true;
    llama_model *model = llama_model_load_from_file(args[1], params);
    check(model, "can't read the vocabulary");
    vocab = llama_model_get_vocab(model);
    for (auto [token, text] : std::vector<std::pair<llama_token *, const char *>>{{&OPEN, "<think>"}, {&CLOSE, "</think>"}, {&CALL, "<|tool_call_start|>"}}) {
        check(tokens(text).size() == 1, "a marker isn't a single token");
        *token = tokens(text)[0];
    }
    caps();
    odds();
    left_alone();
    printf("thinking.h: everything right (<think> %d, </think> %d)\n", OPEN, CLOSE);
    llama_model_free(model);
}
