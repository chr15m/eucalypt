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
                   (let [subs (or (:subscriptions state) (empty-js-map))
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
    (swap! runtime update :component-instances
           (fn [instances]
             (update-fn (or instances (empty-js-map)))))))

(defn- runtime-mounted-info [runtime normalized-component]
  (when runtime
    (get (:mounted-components @runtime) normalized-component)))

(defn- assoc-runtime-mounted-info! [runtime normalized-component info]
  (when runtime
    (swap! runtime update :mounted-components
           (fn [components]
             (assoc (or components (empty-js-map)) normalized-component info)))))

(defn- create-render-state [{:keys [normalized-component container base-namespace runtime]}]
  (let [state {:active true
               :positional-key-counter 0
               :base-namespace (normalize-namespace base-namespace)}
        state (cond-> state
                normalized-component (assoc :normalized-component normalized-component)
                container (assoc :container container)
                runtime (assoc :runtime runtime))]
    (core-atom state)))

(defn- next-positional-key! [render-state]
  (let [next-val (inc (:positional-key-counter @render-state))]
    (swap! render-state assoc :positional-key-counter next-val)
    next-val))

(defn- run-watcher-now [watcher]
  (let [old-watcher *watcher*]
    (try
      (set! *watcher* watcher)
      (watcher)
      (finally
        (set! *watcher* old-watcher)))))

(defn- flush-queued-watchers [runtime]
  (let [queued (:pending-watchers @runtime)]
    (swap! runtime
           (fn [state]
             (-> state
                 (assoc :pending-watchers []
                        :watcher-flush-scheduled? false))))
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

(defn- with-watcher-bound [normalized-component render-state f]
  (let [old-watcher *watcher*
        runtime (render-state-runtime render-state)
        watcher-fn (with-meta* #(modify-dom runtime normalized-component)
                     {:normalized-component normalized-component
                      :should-defer? #(boolean (:active @render-state))
                      :runtime runtime})]
    (try
      (set! *watcher* watcher-fn)
      (f)
      (finally
        (set! *watcher* old-watcher)))))

(defn- remove-watchers-for-component [runtime normalized-component]
  (let [runtime-state (when runtime @runtime)
        subscriptions (get-in runtime-state [:subscriptions normalized-component])]
    (when (and runtime normalized-component)
      (when (seq subscriptions)
        (doseq [{:keys [watchers-atom watcher]} (vals subscriptions)]
          (remove-watcher-from-runtime-queue! watcher)
          (when (and watchers-atom watcher)
            (let [key (watcher-entry-key watcher)]
              (swap! watchers-atom
                     (fn [state]
                       (dissoc (or state (empty-js-map)) key)))))))
      (swap! runtime
             (fn [state]
               (let [subs (or (:subscriptions state) (empty-js-map))
                     new-subs (dissoc subs normalized-component)]
                 (assoc state :subscriptions new-subs)))))
    nil))

(defn- remove-all-runtime-watchers! [runtime]
  (when runtime
    (let [components (keys (or (:subscriptions @runtime) (empty-js-map)))]
      (doseq [component components]
        (remove-watchers-for-component runtime component)))))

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
    (when (not= k :ref)
      (cond
        (= :xmlns k) nil
        :else (set-or-remove-attribute! element k v)))))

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
      (if (and (= "SELECT" (.-tagName element)) (.-multiple element))
        (let [value-set (set value)]
          (doseq [opt (.-options element)]
            (aset opt "selected" (contains? value-set (.-value opt)))))
        (aset element "value" value)))
    element))

(defn- component->hiccup [normalized-component]
  (let [[instance & params] normalized-component]
    (if (:needs-init instance)
      (let [result (apply (:reagent-render instance) params)]
        (aset instance "needs-init" false)
        (if (fn? result)
          (do
            (aset instance "reagent-render" result)
            (apply result params))
          result))
      (apply (:reagent-render instance) params))))

(defn- fetch-or-create-component-instance [a-fn _params-vec component-meta render-state]
  (let [runtime (render-state-runtime render-state)
        component-cache (runtime-component-cache runtime)
        fn-cache (when component-cache (get component-cache a-fn))
        instance-key (if (contains? component-meta :key)
                       (:key component-meta)
                       (if render-state
                         (next-positional-key! render-state)
                         (random-uuid)))
        cached-instance (get-in fn-cache [instance-key :instance])]
    (or cached-instance
        (let [instance {:reagent-render a-fn
                        :needs-init true}]
          (update-component-cache! runtime
                                   (fn [cache]
                                     (let [fn-cache (or (get cache a-fn) (empty-js-map))
                                           new-fn-cache (assoc fn-cache instance-key {:instance instance})]
                                       (assoc cache a-fn new-fn-cache))))
          instance))))

(defn- normalize-component [component render-state]
  (when (vector? component)
    (let [first-element (aget component 0)
          params (subvec component 1)]
      (cond
        (fn? first-element)
        (let [instance (fetch-or-create-component-instance first-element (vec params) (meta component) render-state)]
          (into [instance] params))

        (string? first-element)
        (into [{:reagent-render (fn [] component)}]
              params)

        (map? first-element)
        (let [component-as-map first-element
              render-fn (:reagent-render component-as-map)
              comp-with-lifecycle {:reagent-render render-fn}]
          (into [comp-with-lifecycle] params))))))

(defn- expand-hiccup [hiccup render-state]
  (let [m (meta hiccup)
        res (loop [h hiccup]
              (cond
                (and (vector? h) (fn? (first h)))
                (recur (component->hiccup (normalize-component h render-state)))

                (and (map? h) (:reagent-render h))
                (recur ((:reagent-render h)))

                :else h))]
    (if (and m (vector? res) (not (meta res)))
      (with-meta res m)
      res)))

(defn- hiccup->dom
  ([hiccup render-state]
   (hiccup->dom hiccup (namespace-uri default-namespace) render-state))
  ([hiccup current-ns render-state]
   (let [hiccup (expand-hiccup hiccup render-state)
         result
         (cond
           (or (string? hiccup) (number? hiccup))
           (.createTextNode js/document (str hiccup))

           (vector? hiccup)
           (let [tag (aget hiccup 0)]
             (if (= :<> tag)
               (let [fragment (.createDocumentFragment js/document)]
                 (doseq [child (rest hiccup)]
                   (when-let [child-node (hiccup->dom child current-ns render-state)]
                     (.appendChild fragment child-node)))
                 fragment)
               (create-element hiccup current-ns render-state)))

           (seq? hiccup)
           (let [fragment (.createDocumentFragment js/document)]
             (doseq [item hiccup]
               ;; Preserve metadata when processing sequences
               (let [item-with-meta (if (and (vector? item) (meta item))
                                      (with-meta item (meta item))
                                      item)]
                 (when-let [child-node (hiccup->dom item-with-meta current-ns render-state)]
                   (.appendChild fragment child-node))))
             fragment)

           (or (nil? hiccup) (boolean? hiccup)) nil

           :else
           (.createTextNode js/document (str hiccup)))]
     result)))

(defn- get-hiccup-children [hiccup]
  (let [content (rest hiccup)]
    (if (map? (first content))
      (rest content)
      content)))

(defn- hiccup-seq? [x]
  (and (seq? x)
       (not (string? x))
       (not (vector? x))))

(defn- fully-render-hiccup [hiccup render-state]
  (let [input-meta (meta hiccup)
        is-comp (and (vector? hiccup) (fn? (aget hiccup 0)))
        hiccup (expand-hiccup hiccup render-state)
        merged (or (meta hiccup) input-meta)
        final-meta (if is-comp (assoc (or merged {}) :component-root true) merged)
        result
        (cond
          (or (nil? hiccup) (boolean? hiccup)) nil
          (hiccup-seq? hiccup)
          (mapv #(fully-render-hiccup % render-state) hiccup)

          (vector? hiccup)
          (let [attrs (let [?attrs (aget hiccup 1)]
                        (when (map? ?attrs)
                          ?attrs))
                children (if attrs (subvec hiccup 2) (subvec hiccup 1))
                head (if attrs [(aget hiccup 0) attrs] [(aget hiccup 0)])
                processed-children
                (reduce (fn [acc child]
                          (let [child-is-comp (and (vector? child) (fn? (aget child 0)))
                                processed (fully-render-hiccup child render-state)
                                child-m (cond-> (or (meta child) {})
                                          child-is-comp (assoc :component-root true))]
                            (cond
                              (or (nil? processed) (boolean? processed)) acc

                              ;; Unpack unkeyed fragments
                              (and (fragment? processed) (not (get-key processed)))
                              (into acc (subvec processed 1))

                              ;; Unnest hiccup children
                              (hiccup-seq? child)
                              (into acc processed)

                              :else
                              (let [final-child (if (and (seq child-m) (vector? processed))
                                                  (with-meta processed (merge child-m (or (meta processed) {})))
                                                  processed)]
                                (conj acc final-child)))))
                        [] children)
                res (into head processed-children)]
            (if final-meta (with-meta res final-meta) res))
          :else
          hiccup)]
    result))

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

    (doseq [info (vals keyed-map)]
      (let [d (:dom info)]
        (if (vector? d) (run! remove-node-and-unmount! d) (remove-node-and-unmount! d))))
    (doseq [info unkeyed-pool
            :when (not (:used? info))]
      (let [d (:dom info)]
        (if (vector? d) (run! remove-node-and-unmount! d) (remove-node-and-unmount! d))))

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

(defn- patch-attributes [hiccup-a-rendered hiccup-b-rendered dom-a]
  (let [a-attrs (get-attrs hiccup-a-rendered)
        b-attrs (get-attrs hiccup-b-rendered)
        all-keys (set (concat (keys a-attrs) (keys b-attrs)))]
    (doseq [k all-keys]
      (when (and (not= k :ref) (not= k :xmlns) (not= k :value) (not= k :dangerouslySetInnerHTML))
        (let [old-v (get a-attrs k)
              new-v (get b-attrs k)]
          (when (not= old-v new-v)
            (set-or-remove-attribute! dom-a k new-v)))))))

(defn- realize-deep [x]
  (cond
    ;; Squint's LazyIterable has a `.gen` property. Realize it to a vector.
    (and (seq? x) (aget x "gen"))
    (mapv realize-deep x)

    ;; For other sequential types (vectors, lists), recurse.
    (and (sequential? x) (not (string? x)))
    (into (empty x) (map realize-deep x))

    :else x))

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

     (or (identical? hiccup-a-rendered hiccup-b-rendered)
         (= hiccup-a-rendered hiccup-b-rendered))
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
                 (.insertBefore parent new-node (first dom-a))
                 (run! remove-node-and-unmount! dom-a))
               (.replaceWith dom-a new-node)))
           new-node)

         :else
         (do
           (patch-attributes h-a h-b dom-a)
           (let [a-attrs (get-attrs h-a)
                 b-attrs (get-attrs h-b)
                 a-html (get-in a-attrs [:dangerouslySetInnerHTML :__html])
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
           (let [a-attrs (get-attrs h-a)
                 b-attrs (get-attrs h-b)
                 rt (:runtime (when render-state @render-state))]
             (apply-ref-change dom-a (:ref a-attrs) (:ref b-attrs) rt preserve-ref?))
           (let [a-attrs (get-attrs h-a)
                 b-attrs (get-attrs h-b)
                 b-value (:value b-attrs)]
             (when (and (contains? b-attrs :value) (not= (:value a-attrs) b-value))
               (if (and (= "SELECT" (.-tagName dom-a)) (.-multiple dom-a))
                 (let [value-set (set b-value)]
                   (doseq [opt (.-options dom-a)]
                     (aset opt "selected" (contains? value-set (.-value opt)))))
                 (let [tag (.-tagName dom-a)
                       is-text-input (or (= "INPUT" tag) (= "TEXTAREA" tag))
                       is-active (identical? dom-a (.-activeElement js/document))]
                   (if (and is-text-input is-active)
                     (let [s (.-selectionStart dom-a)
                           e (.-selectionEnd dom-a)]
                       (aset dom-a "value" b-value)
                       (set! (.-selectionStart dom-a) s)
                       (set! (.-selectionEnd dom-a) e))
                     (aset dom-a "value" b-value))))))
           dom-a))))))

(defn- modify-dom [runtime normalized-component]
  (if (contains? (:rendering-components @runtime) normalized-component)
    (when *watcher*
      (queue-watcher! *watcher*))
    (try
      (swap! runtime update :rendering-components (fnil conj #{}) normalized-component)
      (when-let [mounted-info (and runtime
                                   (runtime-mounted-info runtime normalized-component))]
        (let [{:keys [hiccup dom container base-namespace]} mounted-info]
          (if-not (and container (or (identical? container js/document.body) (.-isConnected container)))
            (do
              (remove-watchers-for-component runtime normalized-component)
              (swap! runtime update :mounted-components dissoc normalized-component))
            (let [render-state (create-render-state {:normalized-component normalized-component
                                                     :container container
                                                     :base-namespace (or base-namespace
                                                                         (dom->namespace container))
                                                     :runtime runtime})]
              (remove-watchers-for-component runtime normalized-component)
              (try
                (swap! render-state assoc :positional-key-counter 0)
                (let [new-hiccup-unrendered (with-watcher-bound
                                              normalized-component
                                              render-state
                                              (fn [] (component->hiccup normalized-component)))
                      _ (swap! render-state assoc :positional-key-counter 0)
                      new-hiccup-rendered (fully-render-hiccup new-hiccup-unrendered render-state)]
                  (if (and (vector? hiccup) (= :<> (first hiccup)))
                    (do
                      (swap! render-state assoc :positional-key-counter 0)
                      (patch-children hiccup new-hiccup-rendered container render-state)
                      (let [base-ns (:base-namespace @render-state)]
                        (assoc-runtime-mounted-info! runtime normalized-component
                          {:hiccup new-hiccup-rendered
                           :dom dom
                           :container container
                           :base-namespace base-ns
                           :runtime runtime})))
                    (let [_ (swap! render-state assoc :positional-key-counter 0)
                          new-dom (patch hiccup new-hiccup-rendered dom render-state)
                          base-ns (:base-namespace @render-state)]
                      (assoc-runtime-mounted-info! runtime normalized-component
                        {:hiccup new-hiccup-rendered
                         :dom new-dom
                         :container container
                         :base-namespace base-ns
                         :runtime runtime})
                      (when (not (identical? dom new-dom))
                        (aset container "innerHTML" "")
                        (.appendChild container new-dom)))))
                (finally
                  (swap! render-state assoc :active false)))))))
      (finally
        (flush-refs! runtime)
        (swap! runtime update :rendering-components disj normalized-component)))))

(defn- notify-watchers [watchers]
  (doseq [watcher (vals @watchers)]
    (when watcher
      (if (should-defer-watcher? watcher)
        (queue-watcher! watcher)
        (run-watcher-now watcher)))))

(defn- add-modify-dom-watcher-on-ratom-deref
  "This is where the magic of adding watchers to ratoms happen automatically.
  This is achieved by setting the dnymaic var *watcher* then evaluating reagent-render
  which causes the deref of the ratom to trigger adding the watcher to (.-watchers ratom)"
  [normalized-component render-state]
  (with-watcher-bound
    normalized-component
    render-state
    (fn []
      (let [hiccup (component->hiccup normalized-component)
            base-ns (:base-namespace @render-state)
            dom (hiccup->dom hiccup base-ns render-state)]
        [hiccup dom]))))

(defn- unmount-components [container]
  (when-let [{:keys [runtime]} (get @roots container)]
    (when runtime
      (remove-all-runtime-watchers! runtime))
    (swap! roots dissoc container))
  (doseq [child (vec (aget container "childNodes"))]
    (remove-node-and-unmount! child)))

(defn- update-mounted-info! [runtime normalized-component hiccup dom container render-state]
  (assoc-runtime-mounted-info! runtime normalized-component
                               {:hiccup hiccup
                                :dom dom
                                :container container
                                :base-namespace (:base-namespace @render-state)
                                :runtime runtime}))

(defn- do-render [normalized-component container render-state]
  (unmount-components container)
  (swap! render-state assoc :positional-key-counter 0)
  (try
    (let [runtime (render-state-runtime render-state)
          [hiccup dom] (add-modify-dom-watcher-on-ratom-deref
                         normalized-component
                         render-state)
          _ (swap! render-state assoc :positional-key-counter 0)
          hiccup-rendered (fully-render-hiccup hiccup render-state)]
      (.appendChild container dom)
      (update-mounted-info! runtime normalized-component hiccup-rendered
                            (when-not (fragment? hiccup-rendered) dom)
                            container render-state)
      (when container
        (swap! roots assoc container
               {:container container
                :component normalized-component
                :runtime runtime}))
      (flush-refs! runtime))
    (finally
      (swap! render-state assoc :active false))))

(defn- render-into-container [component container runtime old-root-info]
  (let [rs (create-render-state {:container container :runtime runtime :base-namespace (dom->namespace container)})
        new-comp (normalize-component component rs)]
    (if-let [mounted (and old-root-info (runtime-mounted-info runtime (:component old-root-info)))]
      (let [{:keys [hiccup dom]} mounted
            old-comp (:component old-root-info)]
        (remove-watchers-for-component runtime old-comp)
        (if (and (not (fragment? hiccup)) dom (not (.-parentNode dom)))
          (do-render new-comp container rs)
          (do
            (swap! rs assoc :positional-key-counter 0)
            (let [new-h (fully-render-hiccup (with-watcher-bound new-comp rs #(component->hiccup new-comp)) rs)]
              (swap! rs assoc :positional-key-counter 0)
              (if (fragment? hiccup)
                (do
                  (patch-children hiccup new-h container rs)
                  (update-mounted-info! runtime new-comp new-h nil container rs))
                (let [new-dom (patch hiccup new-h dom rs)]
                  (update-mounted-info! runtime new-comp new-h new-dom container rs)
                  (when-not (identical? dom new-dom)
                    (when (.-parentNode dom)
                      (.replaceWith dom new-dom))
                    (swap! runtime assoc :component-instances (empty-js-map))))))
            (swap! roots assoc container (assoc old-root-info :component new-comp))
            (when-not (identical? old-comp new-comp)
              (swap! runtime update :mounted-components dissoc old-comp))
            (flush-refs! runtime))))
      (do
        (swap! rs assoc :normalized-component new-comp)
        (do-render new-comp container rs)
        (flush-refs! runtime)))))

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
    (let [old-watcher *watcher*]
      (try
        (set! *watcher* nil)
        (get-in @the-ratom path)
        (finally
          (set! *watcher* old-watcher)))))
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
        watcher #(reset! ra (apply f params))
        old-watcher *watcher*]
    (try
      (set! *watcher* watcher)
      (watcher)
      (->Reaction ra)
      (finally
        (set! *watcher* old-watcher)))))

;; Reagent API
(defn render [component container]
  (if-let [root-info (get @roots container)]
    (render-into-container component container (:runtime root-info) root-info)
    (let [runtime (core-atom {:runtime-id (str "runtime-" (random-uuid))
                              :ref-queue (core-atom [])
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
