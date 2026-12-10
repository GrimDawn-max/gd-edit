(ns gd-edit.equation-eval
  (:require [clojure.walk]
            [instaparse.core :as insta]
            [clojure.java.io :as io]
            [clojure.edn :as edn]))

;; Build a parser from the grammar
(insta/defparser parser
  (io/resource "equation.grammar")
  :auto-whitespace :standard)

(defn evaluate
  "Evaluate the equation"
  ([equation-string]
   (evaluate equation-string {}))

  ([equation-string variables]
   ;; (u/print-line "Evaluating:" equation-string)
   (->> (parser equation-string)
        (insta/transform
         {:add +
          :sub -
          :mul *
          :div /
          :exp #(Math/pow %1 %2)
          :identifier #(variables %1)
          :integer edn/read-string
          :float clojure.edn/read-string
          :expr identity}))))

(defn evaluate-float
  "As evaluate, in single precision at every step, as the game works its
  equations: an item requirement of 678.4995 in double precision is 679 to the
  game (a caster off-hand) and one of 227.4996 is 227 (a two-hander); rounding
  each step to a float reproduces both."
  [equation-string variables]
  (let [f #(float (double %))
        op (fn [g] (fn [a b] (f (g (f a) (f b)))))]
    (->> (parser equation-string)
         (insta/transform
          {:add (op +)
           :sub (op -)
           :mul (op *)
           :div (op /)
           :exp (op #(Math/pow %1 %2))
           :identifier #(some-> (variables %1) f)
           :integer edn/read-string
           :float edn/read-string
           :expr identity}))))

