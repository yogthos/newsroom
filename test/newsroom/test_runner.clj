(ns newsroom.test-runner
  "Runs every test namespace, and checks the core against its writ spec."
  (:require [clojure.test :as t]
            [newsroom.analysis-test]
            [newsroom.ask-test]
            [newsroom.auth-test]
            [newsroom.config-test]
            [newsroom.critique-test]
            [newsroom.embed-test]
            [newsroom.entities-test]
            [newsroom.feed-test]
            [newsroom.llm-cache-test]
            [newsroom.jobs-test]
            [newsroom.json-test]
            [newsroom.llm-provider-test]
            [newsroom.llm-stream-test]
            [newsroom.markdown-test]
            [newsroom.narration-test]
            [newsroom.news-spec]
            [newsroom.news-test]
            [newsroom.notes-test]
            [newsroom.onsets-test]
            [newsroom.pipeline-test]
            [newsroom.podcast-test]
            [newsroom.precedents-test]
            [newsroom.progress-test]
            [newsroom.readers-test]
            [newsroom.retrospective-test]
            [newsroom.settings-test]
            [newsroom.plugin-test]
            [newsroom.screen-test]
            [newsroom.search-test]
            [newsroom.secrets-test]
            [newsroom.sources-test]
            [newsroom.store-test]
            [newsroom.style-test]
            [newsroom.trends-test]
            [newsroom.tts-test]
            [newsroom.ui-test]
            [newsroom.walkthrough-test]
            [newsroom.world-test]))

(def namespaces
  '[newsroom.news-spec
    newsroom.analysis-test
    newsroom.ask-test
    newsroom.auth-test
    newsroom.config-test
    newsroom.critique-test
    newsroom.embed-test
    newsroom.feed-test
    newsroom.llm-cache-test
    newsroom.llm-stream-test
    newsroom.markdown-test
    newsroom.news-test
    newsroom.notes-test
    newsroom.podcast-test
    newsroom.precedents-test
    newsroom.progress-test
    newsroom.retrospective-test
    newsroom.screen-test
    newsroom.search-test
    newsroom.store-test
    newsroom.style-test
    newsroom.trends-test
    newsroom.tts-test
    newsroom.pipeline-test
    newsroom.narration-test
    newsroom.jobs-test
    newsroom.plugin-test
    newsroom.secrets-test
    newsroom.settings-test
    newsroom.sources-test
    newsroom.ui-test
    newsroom.walkthrough-test
    newsroom.readers-test
    newsroom.world-test
    newsroom.onsets-test
    newsroom.entities-test
    newsroom.json-test
    newsroom.llm-provider-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
