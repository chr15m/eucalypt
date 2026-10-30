(ns eucalypt
  ;(:refer-clojure :exclude [atom])
  (:require
    ["squint-cljs/core.js" :as squint]))

(def ^:private core-atom squint/atom)

(defn- empty-js-map []
  (js/Map.))

(def default-namespace :html)

(def namespaces
  {:html {:uri "http://www.w3.org/1999/xhtml"}
   :svg {:uri "http://www.w3.org/2000/svg"
         :entry-tags #{"svg"}
         :boundary-tags #{"foreignObject"}}
   :math {:uri "http://www.w3.org/1998/Math/MathML"
          :entry-tags #{"math"}
          :boundary-tags #{"annotation-xml"}}})

(def entry-tag->namespace
  (->> namespaces
       (mapcat (fn [[ns {:keys [entry-tags]}]]
                 (map (fn [tag] [tag ns]) entry-tags)))
       (into {})))

(def uri->namespace
  (->> namespaces
       (keep (fn [[ns {:keys [uri]}]] (when uri [uri ns])))
       (into {})))

(defonce ^:dynamic *watcher* nil)

(defonce roots (core-atom (empty-js-map))) ; roots created by r/render and mounted in DOM

(defn- namespace-uri [ns-key]
  (or (get-in namespaces [ns-key :uri])
      (get-in namespaces [default-namespace :uri])))

(defn- normalize-namespace [uri]
  (let [candidate (or uri (namespace-uri default-namespace))]
    (if (contains? uri->namespace candidate)
      candidate
      (namespace-uri default-namespace))))

(defn- namespace-key [uri]
  (get uri->namespace uri default-namespace))

(defn- next-namespace [current tag-name]
  (let [current-uri (normalize-namespace current)
        current-key (namespace-key current-uri)
        boundary-tags (get-in namespaces [current-key :boundary-tags] #{})
        enter-target (get entry-tag->namespace tag-name)]
    (cond
      enter-target
      (namespace-uri enter-target)

      (contains? boundary-tags tag-name)
      (namespace-uri default-namespace)

      :else
      current-uri)))

(defn- dom->namespace [dom]
  (if (some? dom)
    (normalize-namespace (.-namespaceURI dom))
    (namespace-uri default-namespace)))

(defn- with-meta* [obj m]
  (aset obj "---meta" m)
  obj)

(defn- meta* [obj]
  (aget obj "---meta"))

(defn- remove-watcher-from-runtime-queue! [watcher]
  (when-let [runtime (-> watcher meta* :runtime)]
    (swap! runtime update :pending-watchers
           (fn [queue]
             (let [existing (or queue [])]
               (into [] (remove #(= watcher %) existing)))))))

(defn- watcher-entry-key [watcher]
  (or (-> watcher meta* :normalized-component)
      watcher))

(defn- register-watcher-with-host! [host watchers-atom watcher]
  (let [meta-info (meta* watcher)
        runtime (:runtime meta-info)
        component-key (:normalized-component meta-info)]
    (when (and runtime component-key host)
      (swap! runtime
             (fn [state]
               (let [existing (get-in state [:subscriptions component-key host])]
                 (if (= watcher (:watcher existing))
                   state
                   (let [subs (:subscriptions state)
                         component-map (or (get subs component-key) (empty-js-map))
                         entry {:host host
                                :watchers-atom watchers-atom
                                :watcher watcher}
                         new-component-map (assoc component-map host entry)
                         new-subs (assoc subs component-key new-component-map)]
                     (assoc state :subscriptions new-subs)))))))))

(defn- ensure-watcher-registered! [host watchers-atom]
  (when *watcher*
    (let [watcher-key (watcher-entry-key *watcher*)]
      (when-not (contains? @watchers-atom watcher-key)
        (swap! watchers-atom assoc watcher-key *watcher*)))
    (register-watcher-with-host! host watchers-atom *watcher*)))

(defn- render-state-runtime [render-state]
  (when render-state
    (:runtime @render-state)))

(defn- runtime-component-cache [runtime]
  (when runtime
    (:component-instances @runtime)))

(defn- update-component-cache! [runtime update-fn]
  (when runtime
    (swap! runtime update :component-instances update-fn)))

(defn- runtime-mounted-info [runtime normalized-component]
  (when runtime
    (get (:mounted-components @runtime) normalized-component)))

(defn- assoc-runtime-mounted-info! [runtime normalized-component info]
  (when runtime
    (swap! runtime update :mounted-components assoc normalized-component info)))

(defn- create-render-state [{:keys [base-namespace runtime root-component always-update?]}]
  (core-atom {:active true
              :key-counters {}
              :active-instances #{}
              :root-component root-component
              :always-update? (boolean always-update?)
              :base-namespace (normalize-namespace base-namespace)
              :runtime runtime}))

(defn- next-positional-key! [render-state key-prefix]
  (let [n (inc (get-in @render-state [:key-counters key-prefix] 0))]
    (swap! render-state assoc-in [:key-counters key-prefix] n)
    (str key-prefix ":" n)))

(defn with-watcher [watcher f]
  (let [old-watcher *watcher*]
    (try
      (set! *watcher* watcher)
      (f)
      (finally
        (set! *watcher* old-watcher)))))

(defn- run-watcher-now [watcher]
  (with-watcher watcher watcher))

(defn- flush-queued-watchers [runtime]
  (let [queued (:pending-watchers @runtime)]
    (swap! runtime assoc
           :pending-watchers []
           :watcher-flush-scheduled? false)
    (doseq [watcher queued]
      (run-watcher-now watcher))))

(defn- schedule-watcher-flush! [runtime]
  (when (and runtime (not (:watcher-flush-scheduled? @runtime)))
    (swap! runtime assoc :watcher-flush-scheduled? true)
    (let [flush-fn #(flush-queued-watchers runtime)]
      (if (some? (.-queueMicrotask js/globalThis))
        (.queueMicrotask js/globalThis flush-fn)
        (js/setTimeout flush-fn 0)))))

(defn- queue-watcher!
  [watcher]
  (if-let [runtime (-> watcher meta* :runtime)]
    (do
      (swap! runtime update :pending-watchers (fnil conj []) watcher)
      (schedule-watcher-flush! runtime))
    (run-watcher-now watcher)))

(defn- should-defer-watcher? [watcher]
  (let [meta-info (meta* watcher)
        defer-fn (and meta-info (:should-defer? meta-info))]
    (boolean (and (fn? defer-fn)
                  (defer-fn)))))

(declare hiccup->dom)
(declare modify-dom)

(defn- with-watcher-bound [instance render-state f]
  (let [runtime (render-state-runtime render-state)
        root-comp (:root-component @render-state)
        watcher-fn (with-meta* #(when (:dirty? instance)
                                  (modify-dom runtime root-comp))
                     {:normalized-component instance
                      :instance instance
                      :should-defer? #(or (:active @render-state)
                                          (boolean (seq (:rendering-components @runtime))))
                      :runtime runtime})]
    (with-watcher watcher-fn f)))

(defn- remove-watchers-for-component [runtime normalized-component]
  (let [runtime-state (when runtime @runtime)
        subscriptions (get-in runtime-state [:subscriptions normalized-component])]
    (when (and runtime normalized-component)
      (aset normalized-component "dirty?" false)
      (when (seq subscriptions)
        (doseq [{:keys [watchers-atom watcher]} (vals subscriptions)]
          (remove-watcher-from-runtime-queue! watcher)
          (when (and watchers-atom watcher)
            (let [key (watcher-entry-key watcher)]
              (swap! watchers-atom
                     (fn [state]
                       (dissoc (or state (empty-js-map)) key)))))))
      (swap! runtime update :subscriptions dissoc normalized-component))
    nil))

(defn- remove-all-runtime-watchers! [runtime]
  (when runtime
    (let [components (keys (:subscriptions @runtime))]
      (doseq [component components]
        (remove-watchers-for-component runtime component)))))

(defn- cleanup-unmounted-instances! [runtime active-instances]
  (when runtime
    (doseq [instance (keys (:subscriptions @runtime))]
      (when-not (contains? active-instances instance)
        (remove-watchers-for-component runtime instance)))
    (update-component-cache!
      runtime
      (fn [cache]
        (reduce (fn [acc [a-fn fn-cache]]
                  (let [kept (reduce (fn [m [k inst]]
                                       (if (contains? active-instances inst)
                                         (assoc m k inst)
                                         m))
                                     (empty-js-map)
                                     fn-cache)]
                    (if (pos? (.-size kept))
                      (assoc acc a-fn kept)
                      acc)))
                (empty-js-map)
                cache)))))

;; *** hiccup-to-dom implementation ***

(defn- style-map->css-str [style-map]
  (apply str (map (fn [[k v]] (str k ":" v ";")) style-map)))

(defn- get-event-name [k tag-name]
  (cond
    (and (= :on-change k)
         (#{"INPUT" "TEXTAREA"} tag-name))
    "oninput"
    (= :on-double-click k)
    "ondblclick"
    :else
    (-> (str k)
        .toLowerCase
        (.replaceAll "-" ""))))

(defn- assign-event! [element event-key handler]
  (let [event-name (get-event-name event-key (.-tagName element))]
    (aset element event-name (if (fn? handler) handler nil))))

(defn- apply-style! [element style-val]
  (let [css-text (if (string? style-val)
                   style-val
                   (when (map? style-val)
                     (style-map->css-str style-val)))]
    (if (not-empty css-text)
      (.setAttribute element "style" css-text)
      (.removeAttribute element "style"))))

(defn- apply-class! [element class-val]
  (let [normalized (if (and (sequential? class-val) (not (string? class-val)))
                     (.join (vec (remove nil? class-val)) " ")
                     class-val)]
    (if (or (nil? normalized) (= "" normalized))
      (.removeAttribute element "class")
      (.setAttribute element "class" normalized))))

(defn- queue-ref! [runtime ref-fn element]
  (when (and runtime ref-fn element)
    (swap! (:ref-queue @runtime) conj [ref-fn element])))

(defn- cleanup-ref! [element]
  (when element
    (let [cleanup (aget element "---ref-cleanup")
          ref-fn (aget element "---ref-fn")]
      (cond
        (fn? cleanup) (cleanup)
        (fn? ref-fn) (ref-fn nil))
      (aset element "---ref-cleanup" nil)
      (aset element "---ref-fn" nil))))

(defn- flush-refs! [runtime]
  (when-let [q (:ref-queue (when runtime @runtime))]
    (let [refs @q]
      (when (seq refs)
        (reset! q [])
        (doseq [[ref-fn el] refs]
          (when (fn? ref-fn)
            (let [cleanup (ref-fn el)]
              (when el
                (aset el "---ref-cleanup" (when (fn? cleanup) cleanup))))))))))

(defn- apply-ref-change [element old-ref new-ref runtime preserve-ref?]
  (let [cur-ref (aget element "---ref-fn")
        changed? (if preserve-ref?
                   (and (not (identical? cur-ref new-ref)) (identical? cur-ref old-ref))
                   (not= old-ref new-ref))]
    (when changed?
      (when old-ref (cleanup-ref! element))
      (when new-ref
        (aset element "---ref-fn" new-ref)
        (queue-ref! runtime new-ref element)))))

(defn- set-or-remove-attribute! [element k v]
  (cond
    (.test #"^on[-A-Z]" (str k)) (assign-event! element k v)
    (= :style k) (apply-style! element v)
    (= :class k) (apply-class! element v)
    (or (= :checked k) (= :selected k)) (aset element k v)
    :else (if (nil? v)
            (.removeAttribute element k)
            (.setAttributeNS element nil k v))))

(defn- set-attributes! [element attrs]
  (doseq [[k v] attrs]
    (when (and (not= k :ref) (not= k :xmlns))
      (set-or-remove-attribute! element k v))))

(defn- fragment? [x]
  (and (vector? x) (= :<> (aget x 0))))

(defn- get-key [h]
  (when (vector? h)
    (:key (meta h))))

(defn- parse-tag [tag]
  (let [tag-str (str tag)
        [before-hash after-hash] (.split tag-str "#" 2)
        [tag-name-str & classes-from-before-hash] (.split before-hash #"\.")
        tag-name (if (empty? tag-name-str) "div" tag-name-str)
        [id & classes-from-after-hash] (if after-hash (.split after-hash #"\.") [])
        all-classes (vec (remove empty? (concat classes-from-before-hash classes-from-after-hash)))]
    {:tag-name tag-name
     :id id
     :classes (when (seq all-classes) all-classes)}))

(defn- parse-hiccup [hiccup]
  (let [[tag-keyword & content] hiccup
        {:keys [tag-name id classes]} (parse-tag tag-keyword)
        attrs-from-hiccup (if (map? (first content)) (first content) {})
        final-id (or (:id attrs-from-hiccup) id)
        class-from-hiccup (:class attrs-from-hiccup)
        all-classes (let [tag-classes (or classes [])
                          attr-classes (cond
                                         (nil? class-from-hiccup) []
                                         (string? class-from-hiccup) [class-from-hiccup]
                                         (and (sequential? class-from-hiccup) (not (string? class-from-hiccup))) (vec class-from-hiccup)
                                         :else [class-from-hiccup])
                          combined (vec (concat tag-classes attr-classes))]
                      (when (seq combined) combined))
        attrs-with-id (if final-id (assoc attrs-from-hiccup :id final-id) attrs-from-hiccup)
        final-attrs (if (some? all-classes) (assoc attrs-with-id :class all-classes) (dissoc attrs-with-id :class))
        final-content (if (map? (first content)) (rest content) content)]
    {:tag-name tag-name
     :attrs final-attrs
     :content final-content}))

(defn set-value! [element value preserve-selection?]
  (let [tag (.-tagName element)]
    (if (and (= "SELECT" tag) (.-multiple element))
      (let [value-set (set value)]
        (doseq [opt (.-options element)]
          (aset opt "selected" (contains? value-set (.-value opt)))))
      (if (and preserve-selection?
               (or (= "INPUT" tag) (= "TEXTAREA" tag))
               (identical? element (.-activeElement js/document)))
        (let [s (.-selectionStart element)
              e (.-selectionEnd element)]
          (aset element "value" value)
          (set! (.-selectionStart element) s)
          (set! (.-selectionEnd element) e))
        (aset element "value" value)))))

(defn- create-element [hiccup current-ns render-state]
  (let [{:keys [tag-name attrs content]} (parse-hiccup hiccup)
        value (:value attrs)
        danger-html (get-in attrs [:dangerouslySetInnerHTML :__html])
        attrs-without-value (dissoc attrs :value :dangerouslySetInnerHTML)
        current-ns-normalized (normalize-namespace current-ns)
        element-ns (if (get entry-tag->namespace tag-name)
                     (next-namespace current-ns-normalized tag-name)
                     current-ns-normalized)
        children-ns (next-namespace element-ns tag-name)
        element (.createElementNS js/document element-ns tag-name)]
    (set-attributes! element attrs-without-value)
    (if (some? danger-html)
      (set! (.-innerHTML element) danger-html)
      (doseq [child content]
        (when-let [child-node (hiccup->dom child children-ns render-state)]
          (.appendChild element child-node))))
    (when-let [ref-fn (:ref attrs)]
      (aset element "---ref-fn" ref-fn)
      (queue-ref! (:runtime @render-state) ref-fn element))
    (when (some? value)
      (set-value! element value false))
    element))

(defn- realize-deep [x]
  (cond
    (vector? x)
    (let [res (mapv realize-deep x)]
      (if-let [m (meta x)] (with-meta res m) res))

    (and (seq? x) (not (string? x)))
    (apply list (map realize-deep x))

    :else x))

(defn- component->hiccup [normalized-component]
  (let [[instance & params] normalized-component]
    (if (:needs-init instance)
      (let [result (apply (:reagent-render instance) params)]
        (aset instance "needs-init" false)
        (cond
          (fn? result)
          (do
            (aset instance "reagent-render" result)
            (apply result params))

          (and (map? result) (fn? (:reagent-render result)))
          (let [r (:reagent-render result)]
            (aset instance "reagent-render" r)
            (apply r params))

          :else result))
      (apply (:reagent-render instance) params))))

(defn- fetch-or-create-component-instance [spec component-meta render-state key-prefix]
  (let [a-fn (if (map? spec) (:reagent-render spec) spec)
        runtime (render-state-runtime render-state)
        component-cache (runtime-component-cache runtime)
        fn-cache (when component-cache (get component-cache a-fn))
        instance-key (if (contains? component-meta :key)
                       (str key-prefix ":k:" (:key component-meta))
                       (if render-state
                         (next-positional-key! render-state key-prefix)
                         (str (random-uuid))))
        cached-instance (get fn-cache instance-key)]
    [(or cached-instance
         (let [instance {:reagent-render a-fn
                         :needs-init true}]
           (update-component-cache! runtime
                                    (fn [cache]
                                      (let [fn-cache (or (get cache a-fn) (empty-js-map))
                                            new-fn-cache (assoc fn-cache instance-key instance)]
                                        (assoc cache a-fn new-fn-cache))))
           instance))
     instance-key]))

(defn- component-spec? [x]
  (or (fn? x) (and (map? x) (fn? (:reagent-render x)))))

(defn- component-vec? [x]
  (and (vector? x) (component-spec? (aget x 0))))

(defn- eval-component [comp-vec render-state key-prefix]
  (let [spec (aget comp-vec 0)
        params (realize-deep (subvec comp-vec 1))
        [instance instance-key] (fetch-or-create-component-instance
                                  spec (meta comp-vec) render-state key-prefix)
        runtime (render-state-runtime render-state)]
    (swap! render-state update :active-instances conj instance)
    (if (and (not (:needs-init instance))
             (not (:dirty? instance))
             (not (:always-update? @render-state))
             (= params (:params instance)))
      [(:raw-hiccup instance) instance-key]
      (do
        (remove-watchers-for-component runtime instance)
        (aset instance "params" params)
        (let [raw (with-watcher-bound
                    instance render-state
                    #(realize-deep (component->hiccup (into [instance] params))))]
          (aset instance "raw-hiccup" raw)
          [raw instance-key])))))

(defn- hiccup->dom
  ([hiccup render-state]
   (hiccup->dom hiccup (namespace-uri default-namespace) render-state))
  ([hiccup current-ns render-state]
   (cond
     (or (string? hiccup) (number? hiccup))
     (.createTextNode js/document (str hiccup))

     (vector? hiccup)
     (if (= :<> (aget hiccup 0))
       (let [fragment (.createDocumentFragment js/document)]
         (doseq [child (rest hiccup)]
           (when-let [child-node (hiccup->dom child current-ns render-state)]
             (.appendChild fragment child-node)))
         fragment)
       (create-element hiccup current-ns render-state))

     (or (nil? hiccup) (boolean? hiccup)) nil

     :else
     (.createTextNode js/document (str hiccup)))))

(defn- get-hiccup-children [hiccup]
  (let [content (rest hiccup)]
    (if (map? (first content))
      (rest content)
      content)))

(defn- hiccup-seq? [x]
  (and (seq? x)
       (not (string? x))
       (not (vector? x))))

(defn- fully-render-hiccup
  ([hiccup render-state]
   (fully-render-hiccup hiccup render-state ""))
  ([hiccup render-state key-prefix]
   (let [hiccup (if (and (map? hiccup) (fn? (:reagent-render hiccup)))
                  [hiccup]
                  hiccup)
         input-meta (meta hiccup)]
     (if (component-vec? hiccup)
       (let [[raw instance-key] (eval-component hiccup render-state key-prefix)
             rendered (fully-render-hiccup raw render-state instance-key)
             merged (merge {:component-root true} (or (meta rendered) {}) input-meta)]
         (if (vector? rendered)
           (with-meta rendered merged)
           rendered))
       (cond
         (or (nil? hiccup) (boolean? hiccup)) nil

         (hiccup-seq? hiccup)
         (fully-render-hiccup (into [:<>] (realize-deep hiccup)) render-state key-prefix)

         (vector? hiccup)
         (let [attrs (let [?attrs (aget hiccup 1)]
                       (when (map? ?attrs)
                         ?attrs))
               children (if attrs (subvec hiccup 2) (subvec hiccup 1))
               head (if attrs [(aget hiccup 0) attrs] [(aget hiccup 0)])
               processed-children
               (reduce (fn [acc child]
                         (let [processed (fully-render-hiccup child render-state key-prefix)]
                           (cond
                             (or (nil? processed) (boolean? processed)) acc

                             ;; Unpack unkeyed fragments
                             (and (fragment? processed) (not (get-key processed)))
                             (into acc (subvec processed 1))

                             :else
                             (conj acc processed))))
                       [] children)
               res (into head processed-children)]
           (if input-meta (with-meta res input-meta) res))

         :else
         hiccup)))))

(defn- unmount-node-and-children [node]
  (when node
    (doseq [child (vec (aget node "childNodes"))]
      (unmount-node-and-children child))
    (cleanup-ref! node)))

(defn- remove-node-and-unmount! [node]
  (when node
    (unmount-node-and-children node)
    (.remove node)))

(declare patch)

(defn- count-dom-nodes [hiccup]
  (cond
    (or (nil? hiccup) (boolean? hiccup)) 0
    (fragment? hiccup) (reduce + 0 (map count-dom-nodes (subvec hiccup 1)))
    :else 1))

(defn- get-type [h]
  (cond
    (vector? h) (:tag-name (parse-tag (aget h 0)))
    (or (string? h) (number? h)) :<text>
    :else nil))

(defn- normalized-children [h]
  (reduce (fn [acc c]
            (if (or (nil? c) (boolean? c)) acc (conj acc c)))
          []
          (get-hiccup-children h)))

(defn- patch-children [hiccup-a-rendered hiccup-b-rendered dom-a render-state]
  (let [old-children (normalized-children hiccup-a-rendered)
        new-children (normalized-children hiccup-b-rendered)
        old-dom-nodes (vec (.-childNodes dom-a))
        parent-ns (dom->namespace dom-a)
        dom-idx (core-atom 0)
        old-infos (mapv (fn [child]
                          (let [cnt (count-dom-nodes child)
                                idx @dom-idx
                                nodes (subvec old-dom-nodes idx (+ idx cnt))]
                            (swap! dom-idx + cnt)
                            {:hiccup child
                             :dom (if (= 1 cnt) (first nodes) nodes)
                             :key (get-key child)}))
                        old-children)
        keyed-map (reduce (fn [m info]
                            (if-let [k (:key info)] (assoc m k info) m))
                          {} old-infos)
        unkeyed-pool (reduce (fn [acc info]
                               (if (:key info) acc (conj acc (assoc info :used? false))))
                             [] old-infos)
        new-dom-nodes-nested
        (mapv (fn [new-child]
                (let [k (get-key new-child)
                      is-comp (-> new-child meta :component-root)
                      old-match (if k
                                  (let [m (get keyed-map k)]
                                    (when m (js-delete keyed-map k))
                                    m)
                                  (some (fn [info]
                                          (when (and (not (:used? info))
                                                     (= (get-type (:hiccup info)) (get-type new-child)))
                                            (aset info "used?" true)
                                            info))
                                        unkeyed-pool))
                      pref (or (boolean k) (boolean is-comp))]
                  (if old-match
                    (patch (:hiccup old-match) new-child (:dom old-match) render-state pref)
                    (hiccup->dom new-child parent-ns render-state))))
              new-children)
        new-dom-nodes
        (reduce (fn [acc node]
                  (cond
                    (vector? node) (into acc node)
                    (and node (= 11 (.-nodeType node))) (into acc (vec (.-childNodes node)))
                    node (conj acc node)
                    :else acc))
                [] new-dom-nodes-nested)]

    (doseq [info (concat (vals keyed-map) (remove :used? unkeyed-pool))]
      (let [d (:dom info)]
        (if (vector? d)
          (run! remove-node-and-unmount! d)
          (remove-node-and-unmount! d))))

    (let [num-new (count new-dom-nodes)]
      (dotimes [i num-new]
        (let [desired (nth new-dom-nodes i)
              current (get (.-childNodes dom-a) i)]
          (when-not (identical? desired current)
            (.insertBefore dom-a desired (or current nil)))))
      (while (> (.-length (.-childNodes dom-a)) num-new)
        (remove-node-and-unmount! (.-lastChild dom-a))))
    new-dom-nodes))

(defn- get-attrs [hiccup]
  (let [s (second hiccup)]
    (if (map? s) s {})))

(defn- patch-attributes [a-attrs b-attrs dom-a]
  (let [all-keys (set (concat (keys a-attrs) (keys b-attrs)))]
    (doseq [k all-keys]
      (when (and (not= k :ref) (not= k :xmlns) (not= k :value) (not= k :dangerouslySetInnerHTML))
        (let [old-v (get a-attrs k)
              new-v (get b-attrs k)]
          (when (not= old-v new-v)
            (set-or-remove-attribute! dom-a k new-v)))))))

(defn- text-like? [x]
  (or (string? x) (number? x)))

(defn- patch
  "transform dom-a to dom representation of hiccup-b.
  if hiccup-a and hiccup-b are not the same element type, then a new dom element is created from hiccup-b."
  ([hiccup-a-rendered hiccup-b-rendered dom-a render-state]
   (patch hiccup-a-rendered hiccup-b-rendered dom-a render-state false))
  ([hiccup-a-rendered hiccup-b-rendered dom-a render-state preserve-ref?]
   (cond
     (nil? dom-a)
     (hiccup->dom hiccup-b-rendered (namespace-uri default-namespace) render-state)

     (= hiccup-a-rendered hiccup-b-rendered)
     dom-a

     (and (fragment? hiccup-a-rendered) (fragment? hiccup-b-rendered))
     (let [parent (if (vector? dom-a) (.-parentNode (first dom-a)) (.-parentNode dom-a))]
       (patch-children hiccup-a-rendered hiccup-b-rendered parent render-state))

     (and (text-like? hiccup-a-rendered) (text-like? hiccup-b-rendered) (= (.-nodeType dom-a) 3))
     (do
       (when-not (= (str hiccup-a-rendered) (str hiccup-b-rendered))
         (set! (.-data dom-a) (str hiccup-b-rendered)))
       dom-a)

     :else
     (let [h-a (realize-deep hiccup-a-rendered)
           h-b (realize-deep hiccup-b-rendered)]
       (cond
         (= h-a h-b) dom-a

         (or (not (vector? h-a)) (not (vector? h-b)) (not= (get-type h-a) (get-type h-b)))
         (let [parent (if (vector? dom-a) (.-parentNode (first dom-a)) (.-parentNode dom-a))
               parent-ns (dom->namespace parent)
               new-node (hiccup->dom h-b parent-ns render-state)]
           (if (vector? dom-a)
             (run! remove-node-and-unmount! dom-a)
             (unmount-node-and-children dom-a))
           (when (and dom-a (not (instance? js/DocumentFragment dom-a)))
             (if (vector? dom-a)
               (do
                 (when new-node (.insertBefore parent new-node (first dom-a)))
                 (run! remove-node-and-unmount! dom-a))
               (if new-node
                 (.replaceWith dom-a new-node)
                 (.remove dom-a))))
           new-node)

         :else
         (let [a-attrs (get-attrs h-a)
               b-attrs (get-attrs h-b)]
           (patch-attributes a-attrs b-attrs dom-a)
           (let [a-html (get-in a-attrs [:dangerouslySetInnerHTML :__html])
                 b-html (get-in b-attrs [:dangerouslySetInnerHTML :__html])]
             (cond
               (some? b-html)
               (when (not= a-html b-html)
                 (set! (.-innerHTML dom-a) b-html))

               (some? a-html)
               (do
                 (set! (.-innerHTML dom-a) "")
                 (patch-children h-a h-b dom-a render-state))

               :else
               (patch-children h-a h-b dom-a render-state)))
           (let [rt (:runtime (when render-state @render-state))]
             (apply-ref-change dom-a (:ref a-attrs) (:ref b-attrs) rt preserve-ref?))
           (let [b-value (:value b-attrs)]
             (when (and (contains? b-attrs :value) (not= (:value a-attrs) b-value))
               (set-value! dom-a b-value true)))
           dom-a))))))

(defn- update-mounted-info! [runtime normalized-component hiccup dom container render-state]
  (assoc-runtime-mounted-info! runtime normalized-component
                               {:hiccup hiccup
                                :dom dom
                                :container container
                                :base-namespace (:base-namespace @render-state)}))

(defn- patch-root! [runtime root-key old-hiccup new-hiccup dom container render-state]
  (let [new-dom (if (or (fragment? old-hiccup) (fragment? new-hiccup))
                  (do
                    (patch-children (if (fragment? old-hiccup) old-hiccup [:<> old-hiccup])
                                    (if (fragment? new-hiccup) new-hiccup [:<> new-hiccup])
                                    container render-state)
                    (when-not (fragment? new-hiccup)
                      (.-firstChild container)))
                  (let [d (patch old-hiccup new-hiccup dom render-state)]
                    (when-not (identical? dom d)
                      (if d
                        (when-not (.-parentNode d)
                          (aset container "innerHTML" "")
                          (.appendChild container d))
                        (remove-node-and-unmount! dom)))
                    d))]
    (update-mounted-info! runtime root-key new-hiccup new-dom container render-state)))

(defn- modify-dom [runtime normalized-component]
  (let [[root-key mounted-info]
        (when runtime
          (if-let [info (runtime-mounted-info runtime normalized-component)]
            [normalized-component info]
            (first (:mounted-components @runtime))))]
    (if (contains? (:rendering-components @runtime) root-key)
      (when *watcher*
        (queue-watcher! *watcher*))
      (when mounted-info
        (try
          (swap! runtime update :rendering-components (fnil conj #{}) root-key)
          (let [{:keys [hiccup dom container base-namespace]} mounted-info]
            (if-not (and container (or (identical? container js/document.body) (.-isConnected container)))
              (do
                (remove-all-runtime-watchers! runtime)
                (swap! runtime update :mounted-components dissoc root-key))
              (let [render-state
                    (create-render-state
                      {:base-namespace (or base-namespace (dom->namespace container))
                       :runtime runtime
                       :root-component root-key
                       :always-update? false})]
                (try
                  (let [new-hiccup-rendered (fully-render-hiccup root-key render-state)]
                    (cleanup-unmounted-instances! runtime (:active-instances @render-state))
                    (patch-root! runtime root-key hiccup new-hiccup-rendered dom container render-state))
                  (finally
                    (swap! render-state assoc :active false))))))
          (finally
            (flush-refs! runtime)
            (swap! runtime update :rendering-components disj root-key)))))))

(defn- notify-watchers [watchers]
  (let [ws (vals @watchers)]
    (doseq [w ws]
      (when-let [inst (and w (-> w meta* :instance))]
        (aset inst "dirty?" true)))
    (doseq [w ws]
      (when w
        (if (should-defer-watcher? w)
          (queue-watcher! w)
          (run-watcher-now w))))))

(defn- unmount-components [container]
  (when-let [{:keys [runtime]} (get @roots container)]
    (when runtime
      (remove-all-runtime-watchers! runtime))
    (swap! roots dissoc container))
  (doseq [child (vec (aget container "childNodes"))]
    (remove-node-and-unmount! child)))

(defn- do-render [component container render-state]
  (unmount-components container)
  (try
    (let [runtime (render-state-runtime render-state)
          hiccup-rendered (fully-render-hiccup component render-state)
          _ (cleanup-unmounted-instances! runtime (:active-instances @render-state))
          dom (hiccup->dom hiccup-rendered (:base-namespace @render-state) render-state)]
      (when dom
        (.appendChild container dom))
      (update-mounted-info! runtime component hiccup-rendered
                            (when-not (fragment? hiccup-rendered) dom)
                            container render-state)
      (when container
        (swap! roots assoc container
               {:component component
                :runtime runtime}))
      (flush-refs! runtime))
    (finally
      (swap! render-state assoc :active false))))

(defn- render-into-container [component container runtime old-root-info]
  (let [rs (create-render-state
             {:runtime runtime
              :base-namespace (dom->namespace container)
              :root-component component
              :always-update? true})
        old-comp (:component old-root-info)
        mounted (and old-root-info (runtime-mounted-info runtime old-comp))]
    (if (and mounted (or (fragment? (:hiccup mounted))
                         (and (:dom mounted) (.-parentNode (:dom mounted)))))
      (let [{:keys [hiccup dom]} mounted]
        (try
          (let [new-h (fully-render-hiccup component rs)]
            (cleanup-unmounted-instances! runtime (:active-instances @rs))
            (patch-root! runtime component hiccup new-h dom container rs)
            (swap! roots assoc container (assoc old-root-info :component component))
            (when-not (identical? old-comp component)
              (swap! runtime update :mounted-components dissoc old-comp))
            (flush-refs! runtime))
          (finally
            (swap! rs assoc :active false))))
      (do-render component container rs))))

; mirrored as atom below. A deftype implementing the squint ref protocols:
; deref registers the active watcher, reset!/swap! notify watchers and
; cursors. add-watch etc delegate to the backing atom.
(deftype RAtom [base watchers cursors]
  IDeref
  (-deref [this]
    (ensure-watcher-registered! this watchers)
    @base)
  IReset
  (-reset! [_this new-val]
    (let [res (reset! base new-val)]
      (notify-watchers watchers)
      (doseq [c @cursors]
        (notify-watchers (aget c "watchers")))
      res))
  ISwap
  (-swap! [this f] (-reset! this (f @base)))
  (-swap! [this f a] (-reset! this (f @base a)))
  (-swap! [this f a b] (-reset! this (f @base a b)))
  (-swap! [this f a b xs] (-reset! this (apply f @base a b xs)))
  IWatchable
  (-add-watch [this k f]
    (add-watch base k (fn [k _ o n] (f k this o n)))
    this)
  (-remove-watch [_this k]
    (remove-watch base k))
  (-notify-watches [this _oldv _newv]
    (notify-watchers watchers)
    this))

(defn- ratom [initial-value]
  (->RAtom (core-atom initial-value) (core-atom (empty-js-map)) (core-atom #{})))

; *** Reagent API functions *** ;

(deftype Cursor [the-ratom path watchers]
  IDeref
  (-deref [this]
    (ensure-watcher-registered! this watchers)
    (with-watcher nil #(get-in @the-ratom path)))
  ISwap
  (-swap! [_this f]
    (swap! the-ratom
           (fn [state] (assoc-in state path (f (get-in state path))))))
  (-swap! [_this f a]
    (swap! the-ratom
           (fn [state] (assoc-in state path (f (get-in state path) a)))))
  (-swap! [_this f a b]
    (swap! the-ratom
           (fn [state] (assoc-in state path (f (get-in state path) a b)))))
  (-swap! [_this f a b xs]
    (swap! the-ratom
           (fn [state] (assoc-in state path (apply f (get-in state path) a b xs)))))
  IReset
  (-reset! [this new-val] (-swap! this (constantly new-val))))

;; Reagent API
(defn cursor [the-ratom path]
  (let [cursors (.-cursors the-ratom)
        found-cursor (some (fn [c] (when (= path (aget c "path")) c)) @cursors)]
    (if (nil? found-cursor)
      (let [this-cursor (->Cursor the-ratom path (core-atom (empty-js-map)))]
        (swap! cursors conj this-cursor)
        this-cursor)
      found-cursor)))

(deftype Reaction [ra]
  IDeref
  (-deref [_this] @ra)
  ISwap
  (-swap! [_this _f] (throw (js/Error. "Reactions are readonly")))
  IReset
  (-reset! [_this _v] (throw (js/Error. "Reactions are readonly"))))

;; Reagent API
(defn reaction [f & params]
  (let [ra (ratom nil)
        watcher #(reset! ra (apply f params))]
    (run-watcher-now watcher)
    (->Reaction ra)))

;; Reagent API
(defn render [component container]
  (if-let [root-info (get @roots container)]
    (render-into-container component container (:runtime root-info) root-info)
    (let [runtime (core-atom {:ref-queue (core-atom [])
                              :component-instances (empty-js-map)
                              :pending-watchers []
                              :watcher-flush-scheduled? false
                              :mounted-components (empty-js-map)
                              :subscriptions (empty-js-map)
                              :rendering-components #{}})]
      (render-into-container component container runtime nil))))

;; Reagent API
#_:clj-kondo/ignore
(def atom ratom)
