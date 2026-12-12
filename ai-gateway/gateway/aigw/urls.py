from django.urls import path

from . import views

urlpatterns = [
    path("healthz", views.healthz),
    path("v1/complete", views.complete),
]
