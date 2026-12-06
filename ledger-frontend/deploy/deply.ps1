Set-Location C:\Ledger\ledger-frontend\
git pull
npm i -f
npm run build
Remove-Item C:\Tomcat\webapps\ledger\ -Recurse
Copy-Item .\ledger -Recurse C:\Tomcat\webapps\ledger