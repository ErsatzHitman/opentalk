Input/output vectors recorded from the Rust sources of OpenTalk, which is in the git
history: tools/release/LAST_RUST.md names its last commit. Do not edit them. One file for each function,
{"fn":..,"cases":[{"in":..,"out":..}]}. index.json lists every function, its file and the number of cases.
All keys in here are fake.
Added later, from the same sources: unicode.sigma_classes and unicode.final_sigma (tools/gen/sigma.rs), and core.config.save
(the bytes that Config::save writes for a file it has loaded).
core.cleanup.lists.in_sentences: before_ai (process_pre_llm, standard mode, no dictionary) for each word of the lists that no
other file covers, and for the limits of the steps.
