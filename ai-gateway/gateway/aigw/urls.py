from django.urls import path

from . import views

urlpatterns = [
    path("healthz", views.healthz),
    path("v1/complete", views.complete),
    path("v1/chat/completions", views.chat_completions),
]
