import json
import urllib.request

GATEWAY_URL = "http://localhost:8000/v1/chat/completions"
API_KEY = "prism-sk-research-4d5e6f"
EVAL_FILE = "data/routing_eval.jsonl"

prism_correct = 0
baseline_correct = 0
total = 0

print(f"{'ID':<10} {'Expected':<8} {'Prism':<8} {'Baseline':<8} {'Result'}")
print("-" * 55)

with open(EVAL_FILE, "r", encoding="utf-8") as f:
    for line in f:
        line = line.strip()
        if not line:
            continue
        item = json.loads(line)
        total += 1
        prompt = item["prompt"]
        expected = item["expected_tier"]

        # Naive length-only baseline (>150 chars => smart, else fast)
        baseline_tier = "smart" if len(prompt) > 150 else "fast"
        if baseline_tier == expected:
            baseline_correct += 1

        payload = json.dumps({
            "model": "auto",
            "messages": [{"role": "user", "content": prompt}]
        }).encode("utf-8")

        req = urllib.request.Request(
            GATEWAY_URL,
            data=payload,
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {API_KEY}"
            },
            method="POST"
        )

        with urllib.request.urlopen(req) as resp:
            provider = resp.headers.get("X-Prism-Provider", "")
            prism_tier = "smart" if "large" in provider else "fast"

        ok = prism_tier == expected
        if ok:
            prism_correct += 1

        mark = "PASS" if ok else "FAIL"
        print(f"{item['id']:<10} {expected:<8} {prism_tier:<8} {baseline_tier:<8} {mark}")

print("-" * 55)
print(f"Prism Smart Router Accuracy  : {prism_correct}/{total} ({prism_correct / total * 100:.1f}%)")
print(f"Length-Only Baseline Accuracy: {baseline_correct}/{total} ({baseline_correct / total * 100:.1f}%)")