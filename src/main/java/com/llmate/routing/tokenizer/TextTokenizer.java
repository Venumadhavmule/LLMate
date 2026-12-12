package com.llmate.routing.tokenizer;

/** Counts the tokens of a text for one model family. Implementations must be thread-safe. */
@FunctionalInterface
public interface TextTokenizer {

    int count(String text);
}
