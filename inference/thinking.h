// Experiment: ends the model's reasoning early, with a cap or growing odds (Thinking.kt). One step of the sampler chain (hven.cpp),
// between the penalties and top-k. It acts only between the tokens <think> and </think> of the reply being written, and it
// follows the tokens the model wrote, never text. Tests without inference: thinking_test.cpp.
#pragma once

#include <algorithm>
#include <cmath>
#include <string>
#include <vector>

#include "llama.h"

// Length of the longest prefix of s that doesn't end halfway through a UTF-8 character.
// A token can stop in the middle of one (emoji, accented letters); the rest comes with the next token.
static size_t complete_utf8_len(const std::string &s) {
    size_t i = s.size();
    // Step back over continuation bytes (10xxxxxx) to the first byte of the last character.
    while (i > 0 && s.size() - i < 3 && (static_cast<unsigned char>(s[i - 1]) & 0xC0) == 0x80) i--;
    if (i == 0) return s.size();
    unsigned char lead = s[i - 1];
    size_t needed = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1;
    return s.size() - (i - 1) >= needed ? s.size() : i - 1;
}

struct Thinking {
    enum Method { OFF, CAP, ODDS };  // the same numbers as Thinking.kt
    enum Event { NATURAL, FORCED, UNCLOSED };
    const llama_vocab *vocab;
    llama_token open, close, call;  // open and close are null for a model whose markers aren't single tokens
    float temperature;
    int method = OFF;
    float value = 0;

    int blocks = 0, tokens = 0;   // in this reply, the markers excluded
    std::vector<double> events;   // for each block: its reasoning tokens, how it ended (Event)
    bool inside = false, forced = false;
    int n = 0;         // reasoning tokens in this block
    std::string text;  // this block's, to see whether it stops halfway through a character

    void clear() {
        blocks = tokens = n = 0;
        events.clear();
        inside = forced = false;
        text.clear();
    }

    void log(Event event) { events.insert(events.end(), {static_cast<double>(n), static_cast<double>(event)}); }
};

// Before a token is picked. A masked closing token (a call is being written) and half a character are left alone.
static void thinking_apply(llama_sampler *sampler, llama_token_data_array *candidates) {
    auto *t = static_cast<Thinking *>(sampler->ctx);
    if (t->method == Thinking::OFF || !t->inside) return;
    if (candidates->size <= static_cast<size_t>(t->close)) return;
    auto *closing = candidates->data + t->close;  // still in the vocabulary's order: nothing has sorted them yet
    if (closing->id != t->close || closing->logit == -INFINITY) return;
    if (complete_utf8_len(t->text) < t->text.size()) return;
    if (t->method == Thinking::ODDS) closing->logit += t->temperature * std::log(2.0f) * t->n / t->value;
    if (t->method == Thinking::CAP && t->n >= t->value) {
        t->forced = true;
        candidates->data[0] = *closing;  // the only one left: the rest of the chain picks it as usual
        candidates->size = 1;
    }
}

// After a token was picked, once for each.
static void thinking_accept(llama_sampler *sampler, llama_token token) {
    auto *t = static_cast<Thinking *>(sampler->ctx);
    if (t->method == Thinking::OFF) return;
    if (!t->inside) {
        if (token != t->open) return;
        t->inside = true;
        t->blocks++;
        t->n = 0;
        t->text.clear();
    } else if (token == t->close || token == t->call || llama_vocab_is_eog(t->vocab, token)) {
        t->log(token != t->close ? Thinking::UNCLOSED : t->forced ? Thinking::FORCED : Thinking::NATURAL);
        t->inside = t->forced = false;
    } else if (token != t->open) {
        char piece[256];
        t->text.append(piece, std::max(0, llama_token_to_piece(t->vocab, token, piece, sizeof piece, 0, true)));
        t->n++;
        t->tokens++;
    }
}

// In llama.cpp's order: name, accept, apply, reset, clone, free. The rest is for samplers on a GPU.
static llama_sampler_i thinking_sampler = {
    [](const llama_sampler *) { return "thinking"; },
    thinking_accept,
    thinking_apply,
    [](llama_sampler *sampler) { static_cast<Thinking *>(sampler->ctx)->clear(); },
    nullptr,
    [](llama_sampler *sampler) { delete static_cast<Thinking *>(sampler->ctx); },
};
