import azure.functions as func
import joblib
import json
from pathlib import Path

# Initialize Azure Functions application
app = func.FunctionApp(
    http_auth_level=func.AuthLevel.FUNCTION
)

# Load the trained model once when the Function starts
MODEL_PATH = Path(__file__).parent / "email_priority_model.pkl"
model = joblib.load(MODEL_PATH)


def predict_email(subject, body):
    email_text = f"{subject} {body}"

    prediction = model.predict([email_text])[0]

    probabilities = model.predict_proba([email_text])[0]
    confidence = max(probabilities) * 100

    return {
        "priority": str(prediction),
        "confidence": round(float(confidence), 2)
    }


@app.route(
    route="classify-emails",
    methods=["POST"]
)
def classify_emails(req: func.HttpRequest) -> func.HttpResponse:

    try:
        # Receive emails from Express backend
        data = req.get_json()
        emails = data.get("emails", [])

        if not isinstance(emails, list):
            return func.HttpResponse(
                json.dumps({"error": "Invalid emails format"}),
                status_code=400,
                mimetype="application/json"
            )

        results = []

        for email in emails:

            if not isinstance(email, dict):
                continue

            subject = email.get("subject", "")
            body = email.get("body", "")

            prediction = predict_email(subject, body)

            results.append({
                "id": email.get("id"),
                "subject": subject,
                "priority": prediction["priority"],
                "confidence": prediction["confidence"]
            })

        return func.HttpResponse(
            json.dumps({"results": results}),
            status_code=200,
            mimetype="application/json"
        )

    except ValueError:
        return func.HttpResponse(
            json.dumps({"error": "Invalid JSON request"}),
            status_code=400,
            mimetype="application/json"
        )

    except Exception as e:
        return func.HttpResponse(
            json.dumps({"error": str(e)}),
            status_code=500,
            mimetype="application/json"
        )
