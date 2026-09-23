(ns component-reconciliation.test
  (:require ["vitest" :refer [describe it afterEach]]
            [eucalypt :as r]
            [helpers :as th]))

(afterEach
 (fn []
   (set! (.-innerHTML js/document.body) "")))

(defn x-comp [children]
  (into [:<>] children))

(defn app-comp [{:keys [i]}]
  (if (== i 0)
    [:div
     (with-meta [x-comp ["1"]] {:key 1})
     (with-meta [x-comp ["2"]] {:key 2})]
    [:div
     (with-meta [x-comp ["2"]] {:key 2})
     (with-meta [x-comp ["1"]] {:key 1})]))

(describe "Component reconciliation"
  (fn []
    (it "should handle reordering components that return Fragments"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)

          ;; Initial render: 1 then 2
          (r/render [app-comp {:i 0}] container)
          (th/assert-equal (.-textContent container) "12")

          (let [first-node (-> container .-firstChild .-firstChild)]
            ;(js/console.log "Initial first node text:" (.-textContent first-node))
            ;(js/console.log "Initial first node outerHTML:" (.-outerHTML first-node))
            (th/assert-equal (.-textContent first-node) "1")

            ;; Re-render: 2 then 1
            ;(js/console.log "--- Re-rendering to swap order ---")
            ;(js/console.log "app-comp(1) hiccup:" (pr-str [app-comp {:i 1}]))

            ;; Check internal state before render
            #_ (let [root-info (get @r/roots container)
                     runtime (:runtime root-info)
                     mounted (:mounted-components @runtime)]
                 (js/console.log "Mounted components count:" (count mounted)))

            (r/render [app-comp {:i 1}] container)
            ; (js/console.log "HTML after swap:" (.-innerHTML container))
            (th/assert-equal (.-textContent container) "21")

            ;; Verify the node containing "1" is still the same instance but moved
            (let [new-second-node (-> container .-firstChild .-lastChild)]
              ;(js/console.log "New second node text:" (.-textContent new-second-node))
              ;(js/console.log "New second node outerHTML:" (.-outerHTML new-second-node))
              ;(js/console.log "Nodes are identical?:" (identical? first-node new-second-node))
              (th/assert-equal (identical? first-node new-second-node) true))))))

    (it "should not orphan children"
      (fn []
        (let [state-c (r/atom {:show? false})
              state-a (r/atom {:show? false})
              container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(component-b []
                    [:p "B"])
                  (component-c []
                    (if (:show? @state-c)
                      [:div "data"]
                      [:p "Loading"]))
                  (wrap-c []
                    [component-c])
                  (component-a []
                    (if (:show? @state-a)
                      [component-b]
                      [wrap-c]))]

            (r/render [component-a] container)
            (th/assert-equal (.-innerHTML container) "<p>Loading</p>")

            (swap! state-c assoc :show? true)
            (-> (th/wait-for-render)
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "<div>data</div>")
                         (swap! state-a assoc :show? true)
                         (th/wait-for-render)))
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "<p>B</p>"))))))))

    (it "should remove orphaned elements replaced by Components"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(comp-span []
                    [:span "span in a component"])]
            (r/render [comp-span] container)
            (th/assert-equal (.-innerHTML container) "<span>span in a component</span>")

            (r/render [:div "just a div"] container)
            (-> (th/wait-for-render)
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "<div>just a div</div>")
                         (r/render [comp-span] container)
                         (th/wait-for-render)))
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "<span>span in a component</span>"))))))))

    (it "should remove children when root changes to text node"
      (fn []
        (let [state (r/atom {:alt false})
              container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(comp []
                    (if (:alt @state)
                      "asdf"
                      [:div "test"]))]
            (r/render [comp] container)
            (th/assert-equal (.-innerHTML container) "<div>test</div>")

            (reset! state {:alt true})
            (-> (th/wait-for-render)
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "asdf")
                         (reset! state {:alt false})
                         (th/wait-for-render)))
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "<div>test</div>")
                         (reset! state {:alt true})
                         (th/wait-for-render)))
                (.then (fn []
                         (th/assert-equal (.-innerHTML container) "asdf"))))))))

    (it "should maintain order when setting state (that inserts dom-elements)"
      (fn []
        (let [state (r/atom {:values ["abc"]})
              container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(entry [value]
                    [:div value])
                  (app []
                    [:div
                     (for [v (:values @state)]
                       (with-meta [entry v] {:key v}))
                     [:button "First Button"]
                     [:button "Second Button"]
                     [:button "Third Button"]])]

            (r/render [app] container)
            (th/assert-equal (-> container .-firstChild .-innerHTML)
                             "<div>abc</div><button>First Button</button><button>Second Button</button><button>Third Button</button>")

            (swap! state update :values conj "def")
            (-> (th/wait-for-render)
                (.then (fn []
                         (th/assert-equal (-> container .-firstChild .-innerHTML)
                                          "<div>abc</div><div>def</div><button>First Button</button><button>Second Button</button><button>Third Button</button>")
                         (swap! state update :values conj "ghi")
                         (th/wait-for-render)))
                (.then (fn []
                         (th/assert-equal (-> container .-firstChild .-innerHTML)
                                          "<div>abc</div><div>def</div><div>ghi</div><button>First Button</button><button>Second Button</button><button>Third Button</button>")
                         (reset! state {:values ["abc"]})
                         (th/wait-for-render)))
                (.then (fn []
                         (th/assert-equal (-> container .-firstChild .-innerHTML)
                                          "<div>abc</div><button>First Button</button><button>Second Button</button><button>Third Button</button>"))))))))))

(describe "Tag type reconciliation"
  (fn []
    (it "should reuse matching tags and replace different tags"
      (fn []
        (doseq [[old-tag new-tag reuse?]
                [[:div :div true]
                 [:div.item :div.item true]
                 [:div#item :div#item true]
                 [:div#item.active :div#item.active.extra true]
                 [:span.item :div.item false]]]
          (let [container (.createElement js/document "div")]
            (.appendChild js/document.body container)
            (r/render [:section [old-tag "before"]] container)
            (let [original (.-firstChild (.-firstChild container))]
              (r/render [:section [new-tag "after"]] container)
              (let [updated (.-firstChild (.-firstChild container))]
                (th/assert-equal (identical? original updated) reuse?)
                (th/assert-equal (.-textContent updated) "after")
                (th/assert-equal
                  (.-childElementCount (.-firstChild container)) 1)))))))

    (it "should preserve SVG tag case and namespace when reusing nodes"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (r/render [:svg [:linearGradient#paint.gradient
                           [:stop {:offset "0%"}]]] container)
          (let [original (.-firstChild (.-firstChild container))]
            (r/render [:svg [:linearGradient#paint.gradient.extra
                             [:stop {:offset "100%"}]]] container)
            (let [updated (.-firstChild (.-firstChild container))]
              (th/assert-equal (identical? original updated) true)
              (th/assert-equal (.-localName updated) "linearGradient")
              (th/assert-equal (.-namespaceURI updated)
                               "http://www.w3.org/2000/svg")
              (th/assert-equal
                (.getAttribute (.-firstChild updated) "offset")
                "100%"))))))))

(describe "Children as props (via arguments)"
  (fn []
    (it "should handle various child types passed as props"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(wrapper [child]
                    [:div "prefix-" child "-suffix"])]
            ;; VNode
            (r/render [wrapper [:p "vnode"]] container)
            (th/assert-equal (.-innerHTML container) "<div>prefix-<p>vnode</p>-suffix</div>")

            ;; string
            (r/render [wrapper "string"] container)
            (th/assert-equal (.-innerHTML container) "<div>prefix-string-suffix</div>")

            ;; number
            (r/render [wrapper 123] container)
            (th/assert-equal (.-innerHTML container) "<div>prefix-123-suffix</div>")

            ;; nil
            (r/render [wrapper nil] container)
            (th/assert-equal (.-innerHTML container) "<div>prefix--suffix</div>")

            ;; boolean
            (r/render [wrapper true] container)
            (th/assert-equal (.-innerHTML container) "<div>prefix--suffix</div>")
            (r/render [wrapper false] container)
            (th/assert-equal (.-innerHTML container) "<div>prefix--suffix</div>")))))

    (it "should handle multiple children passed as props"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(wrapper [& children]
                    (into [:div "wrapper-"] children))]
            (r/render [wrapper [:p "one"] [:p "two"]] container)
            (th/assert-equal (.-innerHTML container) "<div>wrapper-<p>one</p><p>two</p></div>")))))

    (it "should handle children passed as a list"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(wrapper [children]
                    [:ul (for [c children]
                           (with-meta [:li c] {:key c}))])]
            (r/render [wrapper ["a" "b" "c"]] container)
            (th/assert-equal (.-innerHTML container) "<ul><li>a</li><li>b</li><li>c</li></ul>")))))

    (it "should ignore extra arguments if not used"
      (fn []
        (let [container (.createElement js/document "div")]
          (.appendChild js/document.body container)
          (letfn [(explicit-child-component []
                    [:div "explicit"])]
            (r/render [explicit-child-component "ignored"] container)
            (th/assert-equal (.-innerHTML container) "<div>explicit</div>")))))))

(describe "Nested component evaluation"
  (fn []
    (it "should render a nested form-1 component once on mount"
      (fn []
        (let [container (.createElement js/document "div")
              calls (atom {:parent 0 :child 0})]
          (.appendChild js/document.body container)
          (letfn [(child []
                    (swap! calls update :child inc)
                    [:span "child"])
                  (parent []
                    (swap! calls update :parent inc)
                    [:div [child]])]
            (r/render [parent] container)
            (js/console.log "Nested form-1 mount:" (pr-str @calls))
            (th/assert-equal (.-innerHTML container)
                             "<div><span>child</span></div>")
            (th/assert-equal @calls {:parent 1 :child 1})))))

    (it "should initialize and render a nested form-2 component once"
      (fn []
        (let [container (.createElement js/document "div")
              calls (atom {:parent 0 :init 0 :render 0})]
          (.appendChild js/document.body container)
          (letfn [(child []
                    (swap! calls update :init inc)
                    (let [local-state (r/atom "child")]
                      (fn []
                        (swap! calls update :render inc)
                        [:span @local-state])))
                  (parent []
                    (swap! calls update :parent inc)
                    [:div [child]])]
            (r/render [parent] container)
            (js/console.log "Nested form-2 mount:" (pr-str @calls))
            (th/assert-equal (.-innerHTML container)
                             "<div><span>child</span></div>")
            (th/assert-equal @calls {:parent 1 :init 1 :render 1})))))))

(describe "Nested component updates"
  (fn []
    (it "should skip an unchanged child on a parent update"
      (fn []
        (let [container (.createElement js/document "div")
              parent-state (r/atom 0)
              child-renders (atom 0)]
          (.appendChild js/document.body container)
          (letfn [(child [label]
                    (swap! child-renders inc)
                    [:span label])
                  (parent []
                    [:div
                     [:p @parent-state]
                     [child "child"]])]
            (r/render [parent] container)
            (th/assert-equal @child-renders 1)
            (reset! parent-state 1)
            (-> (th/wait-for-render)
                (.then
                  (fn []
                    (js/console.log "Unchanged child renders:"
                                    @child-renders)
                    (th/assert-equal
                      (.-innerHTML container)
                      "<div><p>1</p><span>child</span></div>")
                    (th/assert-equal @child-renders 1))))))))

    (it "should render a child when its argument changes"
      (fn []
        (let [container (.createElement js/document "div")
              label (r/atom "before")
              child-renders (atom 0)]
          (.appendChild js/document.body container)
          (letfn [(child [text]
                    (swap! child-renders inc)
                    [:span text])
                  (parent []
                    [:div [child @label]])]
            (r/render [parent] container)
            (th/assert-equal @child-renders 1)
            (reset! label "after")
            (-> (th/wait-for-render)
                (.then
                  (fn []
                    (js/console.log "Changed child argument renders:"
                                    @child-renders)
                    (th/assert-equal (.-innerHTML container)
                                     "<div><span>after</span></div>")
                    (th/assert-equal @child-renders 2))))))))

    (it "should retain child subscriptions after a parent update"
      (fn []
        (let [container (.createElement js/document "div")
              parent-state (r/atom 0)
              calls (atom {:init 0 :render 0})]
          (.appendChild js/document.body container)
          (letfn [(child []
                    (swap! calls update :init inc)
                    (let [local-state (r/atom 0)]
                      (fn []
                        (swap! calls update :render inc)
                        [:button
                         {:on-click #(swap! local-state inc)}
                         @local-state])))
                  (parent []
                    [:div
                     [:p @parent-state]
                     [child]])]
            (r/render [parent] container)
            (th/assert-equal @calls {:init 1 :render 1})
            (let [button (.querySelector container "button")]
              (reset! parent-state 1)
              (-> (th/wait-for-render)
                  (.then
                    (fn []
                      (js/console.log "Child after parent update:"
                                      (pr-str @calls))
                      (th/assert-equal
                        (.-innerHTML container)
                        "<div><p>1</p><button>0</button></div>")
                      (th/assert-equal
                        (identical?
                          button (.querySelector container "button"))
                        true)
                      (.click button)
                      (th/wait-for-render)))
                  (.then
                    (fn []
                      (js/console.log "Child after local update:"
                                      (pr-str @calls))
                      (th/assert-equal
                        (.-innerHTML container)
                        "<div><p>1</p><button>1</button></div>")
                      (th/assert-equal
                        (identical?
                          button (.querySelector container "button"))
                        true)
                      (th/assert-equal
                        @calls {:init 1 :render 2})))))))))))

(describe "Component initialization"
  (fn []
    (it "should not crash when setting state in constructor"
        (fn []
          (let [state-in-constructor (atom nil)
                container (.createElement js/document "div")]
            (.appendChild js/document.body container)
            (letfn [(foo []
                      (let [local-state (r/atom {:preact "awesome"})]
                        (reset! state-in-constructor @local-state)
                        (fn []
                          [:div (js/JSON.stringify (clj->js @local-state))])))]
              (r/render [foo] container)
              (th/assert-equal @state-in-constructor {:preact "awesome"})))))

    (it "should initialize props but not state in Component constructor"
        (fn []
          (let [captured-initial-state (atom nil)
                container (.createElement js/document "div")]
            (.appendChild js/document.body container)
            (letfn [(foo [_props]
                      (let [local-state (r/atom nil)]
                        (reset! captured-initial-state @local-state)
                        (fn [props]
                          [:div (js/JSON.stringify (clj->js props))])))]
              (r/render [foo {:bar "baz"}] container)
              (th/assert-equal @captured-initial-state nil)
              (th/assert-equal (.-innerHTML container) "<div>{\"bar\":\"baz\"}</div>")))))))
