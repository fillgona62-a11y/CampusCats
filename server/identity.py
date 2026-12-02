"""Identity estimates used by the campus catalog and community poll."""
import math

NEW = "new"
UNCLEAR = "unclear"
AUTO_THRESHOLD = .60
CLOUD_WEIGHT = .75


def _cloud_scores(comparison, pictured):
    if not comparison or comparison.get("is_cat") is not True:
        return None
    scores = comparison.get("identity_scores")
    if scores is not None and len(scores) == len(pictured) + 2:
        keys = [str(item["id"]) for item in pictured] + [NEW, UNCLEAR]
        return dict(zip(keys, scores))
    confidence = comparison.get("confidence", 0)
    if type(confidence) not in (int, float) or not math.isfinite(confidence) or not 0 <= confidence <= 1:
        return None
    verdict = comparison.get("verdict")
    index = comparison.get("best_candidate_index")
    if verdict == "same_cat" and type(index) is int and 1 <= index <= len(pictured):
        return {str(pictured[index - 1]["id"]): confidence, UNCLEAR: 1 - confidence}
    if verdict == "different_cat":
        return {NEW: confidence, UNCLEAR: 1 - confidence}
    return {UNCLEAR: 1.0}


def estimate(candidates, pictured, comparison, cats, *, usable, config=None, cloud_cat=False):
    from community import distribution

    ranked = sorted(
        ({"cat_id": item["id"], "distance": item["distance"]} for item in candidates),
        key=lambda item: (item["distance"], item["cat_id"]),
    )
    probabilities = {str(item["id"]): 0.0 for item in candidates}
    probabilities.update({NEW: 0.0, UNCLEAR: 0.0})
    if not usable:
        probabilities[UNCLEAR] = 1.0
    else:
        local = distribution(ranked, config) if ranked or cats else {NEW: 1.0}
        cloud = _cloud_scores(comparison, pictured)
        if not ranked and not cats and cloud_cat:
            # With an empty catalog and both species checks positive, there is no existing identity to match.
            cloud = {NEW: 1.0}
        if cloud is None:
            cloud = {UNCLEAR: 1.0}
            # A local retrieval score can suggest a choice when no cloud judgment is available.
            local_weight = .50
        else:
            local_weight = 1 - CLOUD_WEIGHT
        for key in probabilities:
            probabilities[key] = local_weight * local.get(key, 0.0) + (1 - local_weight) * cloud.get(key, 0.0)
        # Missing or partial reference photos can lower confidence, especially for a new-cat judgment.
        missing_candidates = set(probabilities) - {NEW, UNCLEAR, *(str(item["id"]) for item in pictured)}
        if comparison:
            for key in missing_candidates:
                probabilities[UNCLEAR] += probabilities[key]
                probabilities[key] = 0.0
        if cats and not pictured:
            probabilities[UNCLEAR] += probabilities[NEW]
            probabilities[NEW] = 0.0
    choice = max(probabilities, key=probabilities.get)
    decision = "poll"
    if choice != UNCLEAR and round(probabilities[choice], 12) > AUTO_THRESHOLD:
        decision = "new" if choice == NEW else "existing"
    return {
        "decision": decision,
        "choice": None if decision == "poll" else choice,
        "calibrated": False,
        "choices": [
            {"key": key, "name": "新猫" if key == NEW else "证据不足" if key == UNCLEAR else
             cats.get(int(key), {}).get("name", "已有档案"), "weight": probability}
            for key, probability in sorted(probabilities.items(), key=lambda item: item[1], reverse=True)
        ],
    }
