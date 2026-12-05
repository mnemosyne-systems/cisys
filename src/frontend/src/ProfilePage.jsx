/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { Save } from "lucide-react";
import { Button } from "./components/ui/button";
import { Label } from "./components/ui/label";
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from "./components/ui/card";
import PageHeader from "./components/layout/PageHeader";

/**
 * Signed-in user profile page: account summary and personal email notification
 * preferences.
 */
export default function ProfilePage({ api, user, role }) {
  const { t } = useTranslation();
  const [draft, setDraft] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  useEffect(() => {
    let cancelled = false;
    api("/profile/notifications")
      .then((data) => {
        if (!cancelled) {
          setDraft(data);
        }
      })
      .catch((e) => {
        if (!cancelled) {
          setError(e.message);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [api]);

  async function submit(e) {
    e.preventDefault();
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const saved = await api("/profile/notifications", {
        method: "PUT",
        body: JSON.stringify({
          myBuilds: draft.myBuilds,
          buildComments: draft.buildComments,
          otherBuilds: draft.otherBuilds,
        }),
      });
      setDraft(saved);
      setNotice(t("profile.notificationsSaved"));
    } catch (e) {
      setError(e.message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <main id="profile" className="page-container">
      <PageHeader title={t("profile.title")} />
      <Card className="project-card">
        <CardHeader>
          <CardTitle>{role}</CardTitle>
          <CardDescription>
            {t("profile.signedInAs", { username: user.username })}
          </CardDescription>
        </CardHeader>
      </Card>
      <Card className="project-card">
        <CardHeader>
          <CardTitle>{t("profile.notificationsTitle")}</CardTitle>
          <CardDescription>
            {t("profile.notificationsDescription")}
          </CardDescription>
        </CardHeader>
        <CardContent>
          {error && (
            <div className="error-message" role="alert">
              {error}
            </div>
          )}
          {notice && (
            <div className="success-message" role="status">
              {notice}
            </div>
          )}
          {!draft ? (
            !error && <p role="status">{t("profile.notificationsLoading")}</p>
          ) : (
            <form onSubmit={submit}>
              {draft.emailConfigured === false && (
                <p className="field-hint mb-4">
                  {t("profile.notificationsNotConfigured")}
                </p>
              )}
              <div className="settings-form">
                <div className="form-field">
                  <Label htmlFor="profile-notify-my-builds">
                    {t("profile.notificationsMyBuildsLabel")}
                  </Label>
                  <span className="private-choice gap-2">
                    <input
                      id="profile-notify-my-builds"
                      type="checkbox"
                      checked={draft.myBuilds}
                      onChange={(e) =>
                        setDraft((d) => ({ ...d, myBuilds: e.target.checked }))
                      }
                    />
                    <span>{t("profile.notificationsMyBuilds")}</span>
                  </span>
                </div>
                <div className="form-field">
                  <Label htmlFor="profile-notify-build-comments">
                    {t("profile.notificationsBuildCommentsLabel")}
                  </Label>
                  <span className="private-choice gap-2">
                    <input
                      id="profile-notify-build-comments"
                      type="checkbox"
                      checked={draft.buildComments}
                      onChange={(e) =>
                        setDraft((d) => ({
                          ...d,
                          buildComments: e.target.checked,
                        }))
                      }
                    />
                    <span>{t("profile.notificationsBuildComments")}</span>
                  </span>
                </div>
                <div className="form-field">
                  <Label htmlFor="profile-notify-other-builds">
                    {t("profile.notificationsOtherBuildsLabel")}
                  </Label>
                  <span className="private-choice gap-2">
                    <input
                      id="profile-notify-other-builds"
                      type="checkbox"
                      checked={draft.otherBuilds}
                      onChange={(e) =>
                        setDraft((d) => ({
                          ...d,
                          otherBuilds: e.target.checked,
                        }))
                      }
                    />
                    <span>{t("profile.notificationsOtherBuilds")}</span>
                  </span>
                </div>
              </div>
              <div className="flex justify-end mt-4">
                <Button
                  type="submit"
                  size="icon"
                  disabled={busy}
                  title={t("profile.notificationsSave")}
                  aria-label={t("profile.notificationsSave")}
                >
                  <Save size={16} aria-hidden="true" />
                </Button>
              </div>
            </form>
          )}
        </CardContent>
      </Card>
    </main>
  );
}
